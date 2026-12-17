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
import uk.gov.hmrc.agentclientrelationships.audit.AuditKeys.agentRoleChange
import uk.gov.hmrc.agentclientrelationships.audit.AuditKeys.howPartialAuthTerminatedKey
import uk.gov.hmrc.agentclientrelationships.audit.AuditKeys.howRelationshipTerminatedKey
import uk.gov.hmrc.agentclientrelationships.audit.AuditData
import uk.gov.hmrc.agentclientrelationships.audit.AuditService
import uk.gov.hmrc.agentclientrelationships.auth.CurrentUser
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Arn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.NinoWithoutSuffix
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.MtdIt
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.MtdItSupp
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
class MultiAgentRoleDeauthService @Inject() (
  partialAuthRepository: PartialAuthRepository,
  checkRelationshipsService: CheckRelationshipsService,
  deleteRelationshipsService: DeleteRelationshipsService,
  invitationsRepository: InvitationsRepository,
  auditService: AuditService,
  appConfig: AppConfig
)(using ec: ExecutionContext) {

  // This class handles relationship cleanup for multi-role agents (ITSA/VAT)
  // It ensures that all types of a relationship supported by the service are
  // removed (between the client and the agent) when it is triggered
  //
  // Supports a special case for ITSA where the agent has a partial auth for the alternative enrolment type (alt-itsa) which is also removed

  def deleteSameAgentRelationship(
    service: String,
    arn: String,
    clientId: TaxIdentifier, // Required because some services have multiple identifiers (e.g. ITSA has MTD-IT and NINO)
    suppliedClientId: String,
    timestamp: Instant = Instant.now()
  )(using
    request: RequestHeader,
    currentUser: CurrentUser
  ): Future[Boolean] =
    val isMultiRoleService = appConfig.multiRoleEnrolmentMap.contains(service)
    service match {
      case _ if isMultiRoleService =>
        // Clean up the opposite enrolment type for the same agent (if it exists)
        val serviceToCleanup = Service.forId(
          if (appConfig.mainToSupportingMap.isDefinedAt(service))
            appConfig.mainToSupportingMap(service)
          else
            appConfig.supportingToMainMap(service)
        )
        for {
          // Attempt to remove existing alt-itsa partial auth
          altItsaDeauthed <-
            if Seq(MtdIt, MtdItSupp).contains(serviceToCleanup) then
              partialAuthRepository.deauthorise(
                serviceToCleanup.id,
                NinoWithoutSuffix(suppliedClientId),
                Arn(arn),
                timestamp
              )
            else
              Future.successful(false)
          _ =
            if altItsaDeauthed then
              given auditData: AuditData = new AuditData()
              auditData.set(howPartialAuthTerminatedKey, agentRoleChange)
              auditService.sendTerminatePartialAuthAuditEvent(
                arn,
                serviceToCleanup.id,
                suppliedClientId
              )
          // Attempt to remove existing relationship
          relationshipDeauthed <-
            if !clientId.isInstanceOf[NinoWithoutSuffix] then
              checkRelationshipsService
                .checkForRelationshipAgencyLevel(Arn(arn), EnrolmentKey(serviceToCleanup, clientId))
                .flatMap {
                  case (true, _) =>
                    given auditData: AuditData = new AuditData()
                    auditData.set(howRelationshipTerminatedKey, agentRoleChange)
                    deleteRelationshipsService
                      .deleteRelationship(
                        arn = Arn(arn),
                        enrolmentKey = EnrolmentKey(serviceToCleanup, clientId),
                        suppliedClientId = serviceToCleanup.supportedSuppliedClientIdType.createUnderlying(suppliedClientId),
                        affinityGroup = currentUser.affinityGroup,
                        backfillCopyRecord = false
                      )
                      .map(_ => true)
                  case _ => Future.successful(false)
                }
            else
              Future.successful(false)
          // Clean up accepted invitations for deauthorised relationships
          _ <- Future.successful(
            invitationsRepository.deauthAcceptedInvitations(
              service = serviceToCleanup.id,
              optArn = Some(arn),
              clientId = suppliedClientId,
              invitationIdToIgnore = None,
              relationshipEndedBy = endedByClient,
              timestamp = timestamp
            )
          )
        } yield altItsaDeauthed || relationshipDeauthed
      case _ => Future.successful(false)
    }

}
