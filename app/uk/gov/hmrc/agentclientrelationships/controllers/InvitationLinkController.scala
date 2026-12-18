/*
 * Copyright 2023 HM Revenue & Customs
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package uk.gov.hmrc.agentclientrelationships.controllers

import play.api.Logger
import play.api.libs.json.Json
import play.api.mvc.Action
import play.api.mvc.AnyContent
import play.api.mvc.ControllerComponents
import uk.gov.hmrc.agentclientrelationships.auth.AuthActions
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey
import uk.gov.hmrc.agentclientrelationships.model.Invitation
import uk.gov.hmrc.agentclientrelationships.model.Pending
import uk.gov.hmrc.agentclientrelationships.model.invitationLink.InvitationLinkFailureResponse.*
import uk.gov.hmrc.agentclientrelationships.model.invitationLink.ValidateInvitationRequest
import uk.gov.hmrc.agentclientrelationships.model.invitationLink.ValidateInvitationResponse
import uk.gov.hmrc.agentclientrelationships.services.CheckRelationshipsService
import uk.gov.hmrc.agentclientrelationships.services.InvitationLinkService
import uk.gov.hmrc.agentclientrelationships.services.InvitationService
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCCBCNONUKORG
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCCBCORG
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCMTDIT
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCPIR
import uk.gov.hmrc.auth.core.AuthConnector
import uk.gov.hmrc.play.bootstrap.backend.controller.BackendController

import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

@Singleton
class InvitationLinkController @Inject() (
  agentReferenceService: InvitationLinkService,
  invitationService: InvitationService,
  checkRelationshipsService: CheckRelationshipsService,
  val authConnector: AuthConnector,
  val appConfig: AppConfig,
  cc: ControllerComponents
)(using val executionContext: ExecutionContext)
extends BackendController(cc)
with AuthActions {

  val supportedServices: Seq[Service] = appConfig.supportedServicesWithoutPir

  def validateLink(
    uid: String,
    normalizedAgentName: String
  ): Action[AnyContent] = Action.async { request =>
    given play.api.mvc.RequestHeader = request
    agentReferenceService
      .validateLink(uid, normalizedAgentName)
      .map { response =>
        response.fold(
          {
            case AgentReferenceDataNotFound | NormalizedAgentNameNotMatched =>
              Logger(getClass).warn(s"Agent Reference Record not found for uid: $uid")
              NotFound
            case AgentSuspended =>
              Logger(getClass).warn(s"Agent is suspended for uid: $uid")
              Forbidden
          },
          validLinkResponse => Ok(Json.toJson(validLinkResponse))
        )
      }
  }

  def createLink: Action[AnyContent] = Action.async { request =>
    given play.api.mvc.RequestHeader = request
    withAuthorisedAsAgent { arn =>
      agentReferenceService.createLink(arn).map(createLinkResponse => Ok(Json.toJson(createLinkResponse)))
    }
  }
  private def servicesToSearchInvitationsFor(
    enrolments: Seq[EnrolmentKey],
    serviceKeys: Seq[String]
  ): Set[String] = {
    val suppServices = serviceKeys.flatMap(appConfig.mainToSupportingMap.get)
    (enrolments.map(_.service) ++ suppServices).flatMap {
      case "HMRC-NI" | "HMRC-PT" if serviceKeys.contains(HMRCMTDIT) => Seq(HMRCMTDIT)
      case "HMRC-NI" | "HMRC-PT" => Seq(HMRCPIR)
      case HMRCCBCORG | HMRCCBCNONUKORG => Seq(HMRCCBCORG, HMRCCBCNONUKORG)
      case serviceKey => Seq(serviceKey)
    }.toSet
  }

  // scalastyle:off method.length
  def validateInvitationForClient: Action[ValidateInvitationRequest] =
    Action.async(parse.json[ValidateInvitationRequest]) { request =>
      given play.api.mvc.RequestHeader = request
      withAuthorisedClientForServiceKeys(request.body.serviceKeys) { enrolments =>
        agentReferenceService
          .validateInvitationRequest(request.body.uid)
          .flatMap {
            case Right(validateLinkResponse) =>
              val servicesToSearch = servicesToSearchInvitationsFor(enrolments, request.body.serviceKeys)
              val clientIdsToSearch = enrolments.map(e => e.oneTaxIdentifier()).map(_.value)
              invitationService
                .findAllForAgent(
                  validateLinkResponse.arn.value,
                  servicesToSearch,
                  clientIdsToSearch
                )
                .flatMap {
                  case Nil =>
                    Logger(getClass).warn(
                      s"Invitation was not found for UID: ${request.body.uid}, service keys: ${request.body.serviceKeys}"
                    )
                    Future.successful(NotFound)
                  case invitations: Seq[Invitation] =>
                    val invitation = invitations
                      .find(i => i.status.eq(Pending))
                      .getOrElse(
                        invitations
                          .sorted(using Ordering[Invitation](using Ordering.by[Invitation, Instant](_.created).reverse))
                          .head
                      )
                    val isCbcInvitationMismatchingClientEnrolment =
                      invitation.service match {
                        case service @ (HMRCCBCORG | HMRCCBCNONUKORG) =>
                          enrolments.map(_.service).find(s => s == HMRCCBCORG || s == HMRCCBCNONUKORG) match {
                            case Some(enrolmentService) => service != enrolmentService
                            case None => false // Not even possible to happen
                          }
                        case _ => false
                      }
                    for {
                      correctedInvitation <-
                        if isCbcInvitationMismatchingClientEnrolment then
                          correctMismatchingCbcInvitations(invitation)
                        else Future.successful(invitation)
                      existingRelationship <- checkRelationshipsService.findCurrentMainAgent(
                        correctedInvitation,
                        enrolments.find(_.service == correctedInvitation.service)
                      )
                    } yield Ok(
                      Json.toJson(
                        ValidateInvitationResponse(
                          correctedInvitation.invitationId,
                          correctedInvitation.service,
                          validateLinkResponse.name,
                          correctedInvitation.status,
                          correctedInvitation.lastUpdated,
                          existingMainAgent = existingRelationship,
                          correctedInvitation.clientType
                        )
                      )
                    )
                }
            case Left(AgentSuspended) =>
              Logger(getClass).warn(s"Agent is suspended for UID: ${request.body.uid}")
              Future(Forbidden)
            case Left(_) =>
              Logger(getClass).warn(s"Agent Reference Record not found for UID: ${request.body.uid}")
              Future(NotFound)

          }
      }
    }

  private def correctMismatchingCbcInvitations(
    invitation: Invitation
  ): Future[Invitation] = {
    val correctedService =
      invitation.service match {
        case HMRCCBCORG => HMRCCBCNONUKORG
        case HMRCCBCNONUKORG => HMRCCBCORG
        case _ => invitation.service
      }
    invitationService.updateInvitations(
      service = invitation.service,
      clientId = invitation.suppliedClientId,
      clientIdType = invitation.suppliedClientIdType,
      newService = correctedService,
      newClientId = invitation.suppliedClientId,
      newClientIdType = invitation.suppliedClientIdType
    ).map(_ => invitation.copy(service = correctedService))
  }

}
