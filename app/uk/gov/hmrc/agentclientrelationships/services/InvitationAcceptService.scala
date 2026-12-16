/*
 * Copyright 2025 HM Revenue & Customs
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

package uk.gov.hmrc.agentclientrelationships.services

import org.apache.pekko.Done
import play.api.mvc.RequestHeader
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.audit.AuditKeys.*
import uk.gov.hmrc.agentclientrelationships.audit.AuditData
import uk.gov.hmrc.agentclientrelationships.audit.AuditService
import uk.gov.hmrc.agentclientrelationships.auth.CurrentUser
import uk.gov.hmrc.agentclientrelationships.connectors.AgentFiRelationshipConnector
import uk.gov.hmrc.agentclientrelationships.model.*
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCMTDIT
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCMTDITSUPP
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCPIR
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Arn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Vrn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.NinoWithoutSuffix
import uk.gov.hmrc.agentclientrelationships.repository.InvitationsRepository.endedByClient
import uk.gov.hmrc.agentclientrelationships.repository.InvitationsRepository
import uk.gov.hmrc.agentclientrelationships.repository.PartialAuthRepository
import uk.gov.hmrc.agentclientrelationships.util.RequestAwareLogging

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.Success

@Singleton
class InvitationAcceptService @Inject() (
  createRelationshipsService: CreateRelationshipsService,
  emailService: EmailService,
  itsaDeauthAndCleanupService: ItsaDeauthAndCleanupService,
  invitationsRepository: InvitationsRepository,
  partialAuthRepository: PartialAuthRepository,
  agentFiRelationshipConnector: AgentFiRelationshipConnector,
  auditService: AuditService,
  appConfig: AppConfig,
  lockService: MongoLockService
)(using ec: ExecutionContext)
extends RequestAwareLogging {

  // scalastyle:off
  def acceptInvitation(
    invitation: Invitation,
    enrolment: EnrolmentKey
  )(using
    request: RequestHeader,
    currentUser: CurrentUser,
    auditData: AuditData
  ): Future[Invitation] =
    (enrolment.serviceType, enrolment.oneTaxIdentifier()) match {
      case (Service.Vat, vrn: Vrn) =>
        acceptVatInvitation(
          invitation,
          enrolment,
          vrn,
          Service.VatSupp
        )
      case (Service.VatSupp, vrn: Vrn) =>
        acceptVatInvitation(
          invitation,
          enrolment,
          vrn,
          Service.Vat
        )
      case _ =>
        acceptWithCleanup(
          invitation,
          enrolment,
          None
        )
    }

  private def acceptVatInvitation(
    invitation: Invitation,
    enrolment: EnrolmentKey,
    vrn: Vrn,
    counterpart: Service
  )(using
    RequestHeader,
    CurrentUser,
    AuditData
  ): Future[Invitation] = lockService.vatRoleLock(Arn(invitation.arn), vrn) {
    acceptWithCleanup(
      invitation,
      enrolment,
      Some(counterpart)
    )
  }.map(_.getOrElse(throw CreateRelationshipLocked))

  private def acceptWithCleanup(
    invitation: Invitation,
    enrolment: EnrolmentKey,
    counterpart: Option[Service]
  )(using
    RequestHeader,
    CurrentUser,
    AuditData
  ): Future[Invitation] = {
    val timestamp = Instant.now
    val isItsa = Seq(HMRCMTDIT, HMRCMTDITSUPP).contains(invitation.service)
    val isAltItsa = isItsa && enrolment.oneTaxIdentifier().isInstanceOf[NinoWithoutSuffix]
    val nextStatus =
      if (isAltItsa)
        PartialAuth
      else
        Accepted
    for {
      // Remove existing main/supp relationship for arn when changing between main/supp
      _ <-
        if (isItsa)
          itsaDeauthAndCleanupService.deleteSameAgentRelationship(
            service = invitation.service,
            arn = invitation.arn,
            optMtdItId =
              if (isAltItsa)
                None
              else
                Some(enrolment.oneTaxIdentifier().value),
            nino = invitation.suppliedClientId,
            timestamp = timestamp
          )
        else
          counterpart.fold(Future.unit) { service =>
            val clientId = enrolment.oneTaxIdentifier()
            itsaDeauthAndCleanupService
              .deleteFullRelationship(
                Arn(invitation.arn),
                EnrolmentKey(service, clientId),
                clientId
              )
              .flatMap {
                case None => Future.failed(CreateRelationshipLocked)
                case Some(_) =>
                  invitationsRepository.deauthAcceptedInvitations(
                    service = service.id,
                    optArn = Some(invitation.arn),
                    clientId = invitation.suppliedClientId,
                    invitationIdToIgnore = None,
                    relationshipEndedBy = endedByClient,
                    timestamp = timestamp
                  ).map(_ => ())
              }
          }
      // Create relationship
      _ <- createRelationship(
        Arn(invitation.arn),
        invitation.suppliedClientId,
        enrolment,
        isAltItsa,
        timestamp
      )
      // Update invitation
      updated <- invitationsRepository.updateStatus(
        invitation.invitationId,
        nextStatus,
        Some(timestamp)
      )
      // Deauth previously accepted invitations (non blocking)
      _ <- Future.successful(
        if (!appConfig.mainEnrolments.contains(invitation.service))
          invitationsRepository.deauthAcceptedInvitations(
            service = invitation.service,
            optArn = None,
            clientId = invitation.suppliedClientId,
            invitationIdToIgnore = Some(invitation.invitationId),
            relationshipEndedBy = endedByClient,
            timestamp = timestamp
          )
        else
          Future.unit
      )
      // Accept confirmation email (non blocking)
      _ <- Future.successful(emailService.sendAcceptedEmail(invitation, isAltItsa))
    } yield updated
  }

  def createRelationship(
    arn: Arn,
    suppliedClientId: String,
    enrolment: EnrolmentKey,
    isAltItsa: Boolean,
    timestamp: Instant
  )(using
    request: RequestHeader,
    currentUser: CurrentUser,
    auditData: AuditData
  ): Future[Done] = {
    auditData.set(
      key =
        if (isAltItsa)
          howPartialAuthCreatedKey
        else
          howRelationshipCreatedKey,
      value =
        if (currentUser.isStride)
          hmrcAcceptedInvitation
        else
          clientAcceptedInvitation
    )

    enrolment.service match {
      case `HMRCMTDITSUPP` if isAltItsa => // Does not need to deauthorise current agent
        partialAuthRepository
          .create(
            created = timestamp,
            arn = arn,
            service = enrolment.service,
            nino = NinoWithoutSuffix(enrolment.oneIdentifier().value)
          )
          .andThen { case Success(_) => auditService.sendCreatePartialAuthAuditEvent() }
      case `HMRCMTDIT` if isAltItsa => // Deauthorises current agent by updating partial auth
        deauthPartialAuth(enrolment.oneIdentifier().value, timestamp).flatMap { _ =>
          partialAuthRepository
            .create(
              created = timestamp,
              arn = arn,
              service = enrolment.service,
              nino = NinoWithoutSuffix(enrolment.oneIdentifier().value)
            )
            .andThen { case Success(_) => auditService.sendCreatePartialAuthAuditEvent() }
        }
      case `HMRCMTDIT` => // Create relationship automatically deauthorises current itsa agent, manually deauth alt itsa for this nino as a precaution
        deauthPartialAuth(suppliedClientId, timestamp).flatMap { _ =>
          createRelationshipsService
            .createRelationship(
              arn = arn,
              enrolmentKey = enrolment,
              oldReferences = Set(),
              failIfAllocateAgentInESFails = true
            )
            .map(_.getOrElse(throw CreateRelationshipLocked))
        }
      case `HMRCPIR` => // AFI handles its own deauthorisations
        agentFiRelationshipConnector
          .createRelationship(
            arn = arn,
            service = enrolment.service,
            clientId = enrolment.oneIdentifier().value,
            acceptedDate = LocalDateTime.ofInstant(timestamp, ZoneId.systemDefault)
          )
          .andThen { case Success(_) => auditService.sendCreateRelationshipAuditEvent() }
      case _ =>
        createRelationshipsService
          .createRelationship(
            arn = arn,
            enrolmentKey = enrolment,
            oldReferences = Set(),
            failIfAllocateAgentInESFails = true
          )
          .map(_.getOrElse(throw CreateRelationshipLocked))
    }
  }

  private def deauthPartialAuth(
    nino: String,
    timestamp: Instant
  )(using request: RequestHeader): Future[Boolean] = partialAuthRepository
    .findMainAgent(nino)
    .flatMap {
      case Some(mainAuth) =>
        partialAuthRepository
          .deauthorise(
            mainAuth.service,
            NinoWithoutSuffix(mainAuth.nino),
            Arn(mainAuth.arn),
            timestamp
          )
          .map { result =>
            if (result) {
              given auditData: AuditData = new AuditData()
              auditData.set(howPartialAuthTerminatedKey, agentReplacement)
              auditService.sendTerminatePartialAuthAuditEvent(
                arn = mainAuth.arn,
                service = mainAuth.service,
                nino = mainAuth.nino
              )
            }
            result
          }
      case None => Future.successful(false)
    }

}

sealed trait AuthorisationResponseError
extends Exception
case object CreateRelationshipLocked
extends AuthorisationResponseError
