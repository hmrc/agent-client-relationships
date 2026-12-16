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

import play.api.mvc.RequestHeader
import uk.gov.hmrc.agentclientrelationships.connectors.HipConnector
import uk.gov.hmrc.agentclientrelationships.audit.AuditKeys.agentRoleChange
import uk.gov.hmrc.agentclientrelationships.audit.AuditKeys.howPartialAuthTerminatedKey
import uk.gov.hmrc.agentclientrelationships.audit.AuditKeys.howRelationshipTerminatedKey
import uk.gov.hmrc.agentclientrelationships.audit.AuditData
import uk.gov.hmrc.agentclientrelationships.audit.AuditService
import uk.gov.hmrc.agentclientrelationships.auth.CurrentUser
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Arn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.MtdItId
import uk.gov.hmrc.agentclientrelationships.model.identifiers.NinoWithoutSuffix
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Vrn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCMTDIT
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCMTDITSUPP
import uk.gov.hmrc.agentclientrelationships.repository.DeleteRecordRepository
import uk.gov.hmrc.agentclientrelationships.repository.InvitationsRepository.endedByClient
import uk.gov.hmrc.agentclientrelationships.repository.InvitationsRepository
import uk.gov.hmrc.agentclientrelationships.repository.PartialAuthRepository

import uk.gov.hmrc.domain.TaxIdentifier

import java.time.Instant
import javax.inject.Inject
import javax.inject.Singleton
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

// scalastyle:off method.length
@Singleton
class ItsaDeauthAndCleanupService @Inject() (
  partialAuthRepository: PartialAuthRepository,
  checkRelationshipsService: CheckRelationshipsService,
  deleteRelationshipsService: DeleteRelationshipsService,
  deleteRecordRepository: DeleteRecordRepository,
  hipConnector: HipConnector,
  invitationsRepository: InvitationsRepository,
  auditService: AuditService
)(using ec: ExecutionContext) {

  def deleteSameAgentRelationship(
    service: String,
    arn: String,
    optMtdItId: Option[String],
    nino: String,
    timestamp: Instant = Instant.now()
  )(using
    request: RequestHeader,
    currentUser: CurrentUser
  ): Future[Boolean] =
    service match {
      case `HMRCMTDIT` | `HMRCMTDITSUPP` =>
        val serviceToCheck = Service.forId(
          if (service == HMRCMTDIT)
            HMRCMTDITSUPP
          else
            HMRCMTDIT
        )
        for {
          // Attempt to remove existing alt itsa partial auth
          altItsa <- partialAuthRepository.deauthorise(
            serviceToCheck.id,
            NinoWithoutSuffix(nino),
            Arn(arn),
            timestamp
          )
          _ =
            if (altItsa) {
              given auditData: AuditData = new AuditData()
              auditData.set(howPartialAuthTerminatedKey, agentRoleChange)
              auditService.sendTerminatePartialAuthAuditEvent(
                arn,
                serviceToCheck.id,
                nino
              )
            }
          // Attempt to remove existing itsa relationship
          itsa <-
            optMtdItId.fold(Future.successful(false)) { mtdItId =>
              deleteFullRelationship(
                Arn(arn),
                EnrolmentKey(serviceToCheck, MtdItId(mtdItId)),
                NinoWithoutSuffix(nino)
              ).map(_.getOrElse(false))
            }
          // Clean up accepted invitations
          _ <- Future.successful(
            invitationsRepository.deauthAcceptedInvitations(
              service = serviceToCheck.id,
              optArn = Some(arn),
              clientId = nino,
              invitationIdToIgnore = None,
              relationshipEndedBy = endedByClient,
              timestamp = timestamp
            )
          )
        } yield altItsa || itsa
      case _ => Future.successful(false)
    }

  private[services] def deleteFullRelationship(
    arn: Arn,
    enrolmentKey: EnrolmentKey,
    suppliedClientId: TaxIdentifier
  )(using
    request: RequestHeader,
    currentUser: CurrentUser
  ): Future[Option[Boolean]] = checkRelationshipsService
    .checkForRelationshipAgencyLevel(arn, enrolmentKey)
    .flatMap {
      case (true, _) => Future.successful(true)
      case _ =>
        deleteRecordRepository.findBy(arn, enrolmentKey).flatMap {
          case Some(_) => Future.successful(true)
          case None if suppliedClientId.isInstanceOf[Vrn] => hipConnector.hasActiveRelationship(arn, enrolmentKey)
          case None => Future.successful(false)
        }
    }
    .flatMap {
      case true =>
        given auditData: AuditData = new AuditData()
        auditData.set(howRelationshipTerminatedKey, agentRoleChange)
        deleteRelationshipsService
          .deleteRelationship(
            arn = arn,
            enrolmentKey = enrolmentKey,
            suppliedClientId = suppliedClientId,
            affinityGroup = currentUser.affinityGroup,
            backfillCopyRecord = false
          )
      case false => Future.successful(Some(false))
    }

}
