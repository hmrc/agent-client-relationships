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
import play.api.mvc.Action
import play.api.mvc.AnyContent
import play.api.mvc.ControllerComponents
import uk.gov.hmrc.agentclientrelationships.audit.AuditKeys.*
import uk.gov.hmrc.agentclientrelationships.audit.AuditData
import uk.gov.hmrc.agentclientrelationships.audit.AuditService
import uk.gov.hmrc.agentclientrelationships.auth.AuthActions
import uk.gov.hmrc.agentclientrelationships.auth.CurrentUser
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.model
import uk.gov.hmrc.agentclientrelationships.model.identifiers.ClientIdType
import uk.gov.hmrc.agentclientrelationships.model.identifiers.ClientIdentifier
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Vrn
import uk.gov.hmrc.agentclientrelationships.model.invitation.ApiFailureResponse
import uk.gov.hmrc.agentclientrelationships.model.invitation.InvitationFailureResponse.NoPendingInvitation
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey
import uk.gov.hmrc.agentclientrelationships.model.Invitation
import uk.gov.hmrc.agentclientrelationships.model.PartialAuth
import uk.gov.hmrc.agentclientrelationships.model.Pending
import uk.gov.hmrc.agentclientrelationships.services.*
import uk.gov.hmrc.agentclientrelationships.util.RequestAwareLogging
import uk.gov.hmrc.auth.core.AuthConnector
import uk.gov.hmrc.play.bootstrap.backend.controller.BackendController

import javax.inject.Inject
import javax.inject.Singleton
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

@Singleton
class InvitationAcceptController @Inject() (
  invitationService: InvitationService,
  authorisationAcceptService: InvitationAcceptService,
  validationService: ValidationService,
  friendlyNameService: FriendlyNameService,
  auditService: AuditService,
  clientDetailsService: ClientDetailsService,
  val authConnector: AuthConnector,
  val appConfig: AppConfig,
  cc: ControllerComponents
)(using val executionContext: ExecutionContext)
extends BackendController(cc)
with AuthActions
with RequestAwareLogging {

  val supportedServices: Seq[Service] = appConfig.supportedServices

  private val strideRoles = Seq(appConfig.oldAuthStrideRole, appConfig.newAuthStrideRole)

  // scalastyle:off method.length
  def accept(invitationId: String): Action[AnyContent] = Action.async { request =>
    given play.api.mvc.RequestHeader = request
    invitationService
      .findInvitation(invitationId)
      .flatMap {
        case Some(invitation) if invitation.service == Service.VatSupp.id && !appConfig.vatSupportingEnrolmentEnabled =>
          authorisedUser(
            None,
            Vrn(invitation.suppliedClientId),
            strideRoles
          ) { _ =>
            Future.successful(
              if (invitation.status == model.Accepted)
                NoContent
              else
                ApiFailureResponse.UnsupportedService.getResult
            )
          }

        case Some(invitation) =>
          for {
            enrolment <- validationService.validateForEnrolmentKey(
              invitation.service,
              invitation.suppliedClientId,
              Some(ClientIdType.forId(invitation.suppliedClientIdType).enrolmentId)
            )
            (suppliedClientId, optClientId) <- clientDetailsService.expandClientId(enrolment.serviceType, enrolment.oneTaxIdentifier())
            enrolmentKeyForAuth = optClientId.fold(enrolment)(_ => EnrolmentKey(enrolment.serviceType, suppliedClientId))
            refinedEnrolmentKey = optClientId.fold(enrolment)(clientId => EnrolmentKey(enrolment.serviceType, clientId))
            result <-
              authorisedUser(
                None,
                enrolmentKeyForAuth.oneTaxIdentifier(),
                strideRoles
              ) { currentUser =>
                given CurrentUser = currentUser
                given auditData: AuditData = prepareAuditData(invitation, refinedEnrolmentKey)

                invitation.status match {
                  case model.Accepted | PartialAuth => Future.successful(NoContent)
                  case Pending =>
                    authorisationAcceptService
                      .acceptInvitation(invitation, refinedEnrolmentKey)
                      .map { _ =>
                        auditService.sendRespondToInvitationAuditEvent(
                          invitation,
                          accepted = true,
                          isStride = currentUser.isStride,
                          enrolmentKey = Some(refinedEnrolmentKey)
                        )
                        friendlyNameService.updateFriendlyName(invitation, refinedEnrolmentKey)
                        NoContent
                      }
                      .recoverWith {
                        case CreateRelationshipLocked => Future.successful(Locked)
                        case err => throw err
                      }
                  case _ => Future.successful(InternalServerError(s"Invitation could not be accepted. Invitation status is '${invitation.status}'"))
                }
              }
          } yield result

        case _ =>
          val msg = s"Invitation not found for invitationId '$invitationId'"
          Logger(getClass).warn(msg)
          Future.successful(NoPendingInvitation.getResult(msg))
      }
  }

  private def prepareAuditData(
    invitation: Invitation,
    enrolmentKey: EnrolmentKey
  ): AuditData = {
    val auditData: AuditData = new AuditData()
    auditData.set(arnKey, invitation.arn)
    auditData.set(serviceKey, invitation.service)
    auditData.set(clientIdKey, enrolmentKey.oneTaxIdentifier().value)
    auditData.set(clientIdTypeKey, ClientIdentifier(enrolmentKey.oneTaxIdentifier()).typeId)
    auditData.set(invitationIdKey, invitation.invitationId)
    auditData.set(enrolmentDelegatedKey, false)
    auditData.set(etmpRelationshipCreatedKey, false)
    auditData
  }

}
