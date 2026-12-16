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
import org.apache.pekko.actor.ActorSystem
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.{eq => eqs}
import org.mockito.Mockito.*
import org.mockito.stubbing.OngoingStubbing
import org.scalatest.BeforeAndAfterEach
import play.api.ConfigLoader
import play.api.Configuration
import play.api.mvc.AnyContentAsEmpty
import play.api.mvc.RequestHeader
import play.api.test.FakeRequest
import play.api.test.Helpers.*
import uk.gov.hmrc.agentclientrelationships.audit.AuditData
import uk.gov.hmrc.agentclientrelationships.audit.AuditService
import uk.gov.hmrc.agentclientrelationships.auth.CurrentUser
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.connectors.*
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey
import uk.gov.hmrc.agentclientrelationships.model.PartialAuthRelationship
import uk.gov.hmrc.agentclientrelationships.model.RegistrationRelationshipResponse
import uk.gov.hmrc.agentclientrelationships.repository.RelationshipReference.SaRef
import uk.gov.hmrc.agentclientrelationships.repository.SyncStatus.*
import uk.gov.hmrc.agentclientrelationships.repository.{SyncStatus => _, _}
import uk.gov.hmrc.agentclientrelationships.support.ResettingMockitoSugar
import uk.gov.hmrc.agentclientrelationships.support.UnitSpec
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCMTDIT
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.HMRCMTDITSUPP
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Arn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.MtdItId
import uk.gov.hmrc.agentclientrelationships.model.identifiers.NinoWithoutSuffix
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Vrn
import uk.gov.hmrc.domain.AgentCode
import uk.gov.hmrc.domain.Generator
import uk.gov.hmrc.domain.Nino
import uk.gov.hmrc.domain.SaAgentReference
import uk.gov.hmrc.http.UpstreamErrorResponse
import uk.gov.hmrc.play.bootstrap.config.ServicesConfig

import java.time.Instant
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class CheckAndCopyRelationshipServiceSpec
extends UnitSpec
with BeforeAndAfterEach
with ResettingMockitoSugar {

  override def beforeEach(): Unit = {
    super.beforeEach()
    relationshipCopyRepository.reset()
  }

  val testDataGenerator = new Generator()
  val arn: Arn = Arn("AARN0000002")
  val arn2: Arn = Arn("AARN0000003")
  val saAgentRef: SaAgentReference = SaAgentReference("T1113T")
  val mtdItId: MtdItId = MtdItId("ABCDEF123456789")
  val mtdItEnrolmentKey: EnrolmentKey = EnrolmentKey("HMRC-MTD-IT~MTDITID~ABCDEF123456789")
  val mtdItSuppEnrolmentKey: EnrolmentKey = EnrolmentKey("HMRC-MTD-IT-SUPP~MTDITID~ABCDEF123456789")
  val vrn: Vrn = Vrn("101747641")
  val vatEnrolmentKey: EnrolmentKey = EnrolmentKey(Service.Vat, vrn)
  val agentUserId = "testUserId"
  val agentGroupId = "testGroupId"
  val agentCodeForVatDecAgent: AgentCode = AgentCode("oldAgentCode")
  val agentCodeForAsAgent: AgentCode = AgentCode("ABC1234")
  val agentUserForAsAgent: Right[Nothing, AgentUser] = Right(
    AgentUser(
      agentUserId,
      agentGroupId,
      agentCodeForAsAgent,
      arn
    )
  )
  val nino: Nino = testDataGenerator.nextNino
  val testNino: NinoWithoutSuffix = NinoWithoutSuffix(nino.value)

  val defaultRecord: RelationshipCopyRecord = RelationshipCopyRecord(
    arn.value,
    mtdItEnrolmentKey,
    references = Some(Set(SaRef(saAgentRef))),
    syncToETMPStatus = None,
    syncToESStatus = None
  )

  val es = resettingMock[EnrolmentStoreProxyConnector]
  val des = resettingMock[DesConnector]
  val hipConnector = resettingMock[HipConnector]
  val mapping = resettingMock[MappingConnector]
  val auditService = resettingMock[AuditService]
  val deleteRecordRepository = resettingMock[DeleteRecordRepository]
  val agentUserService = resettingMock[AgentUserService]
  val servicesConfig = resettingMock[ServicesConfig]
  val configuration = resettingMock[Configuration]
  val agentCacheProvider = resettingMock[AgentCacheProvider]
  val aucdConnector = resettingMock[AgentUserClientDetailsConnector]
  val partialAuthRepository = resettingMock[PartialAuthRepository]
  val invitationsRepository = resettingMock[InvitationsRepository]
  val itsaDeauthAndCleanupService = resettingMock[ItsaDeauthAndCleanupService]

  when(servicesConfig.getBoolean(eqs("features.copy-relationship.mtd-it"))).thenReturn(true)
  when(servicesConfig.getBoolean(eqs("agent.cache.enabled"))).thenReturn(false)
  when(servicesConfig.getString(any[String])).thenReturn("")
  when(configuration.get[Seq[String]](eqs("internalServiceHostPatterns"))(using any[ConfigLoader[Seq[String]]])).thenReturn(
    Seq(
      "^.*\\.service$",
      "^.*\\.mdtp$",
      "^localhost$"
    )
  )
  val appConfig: AppConfig = new AppConfig(configuration, servicesConfig)

  val needsRetryStatuses: Seq[Option[SyncStatus]] = Seq[Option[SyncStatus]](
    None,
    Some(InProgress),
    Some(IncompleteInputParams),
    Some(Failed)
  )

  val actorSystem: ActorSystem = ActorSystem()
  val relationshipCopyRepository = new FakeRelationshipCopyRecordRepository
  val lockService = new FakeLockService

  val request: FakeRequest[AnyContentAsEmpty.type] = FakeRequest()

  val relationshipsService =
    new CheckAndCopyRelationshipsService(
      hipConnector,
      des,
      mapping,
      relationshipCopyRepository,
      new CreateRelationshipsService(
        es,
        hipConnector,
        relationshipCopyRepository,
        lockService,
        auditService,
        deleteRecordRepository,
        agentUserService,
        aucdConnector,
        appConfig
      ),
      partialAuthRepository,
      invitationsRepository,
      itsaDeauthAndCleanupService,
      auditService,
      appConfig
    )

  "tryCreateITSARelationshipFromPartialAuthOrCopyAcross" should {

    needsRetryStatuses.foreach { status =>
      s"create ETMP relationship and return FoundAndCopied if RelationshipCopyRecord exists with syncToETMPStatus = $status and syncToESStatus = None" in {

        val auditData = new AuditData()

        ninoExists()
        partialAuthDoesNotExist()
        cesaRelationshipExists()
        adminUserExistsForArn()
        relationshipWillBeCreated(mtdItEnrolmentKey)
        sendCreateRelationshipAuditEvent()()
        deleteSameAgentOtherItsaService()

        val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)

        await(check) shouldBe FoundAndCopied

        verifyEtmpRecordCreated()
        val auditDetails = verifyAuditEventSent()
        auditDetails("etmpRelationshipCreated") shouldBe true
        await(relationshipCopyRepository.findBy(arn, mtdItEnrolmentKey)).value.syncToETMPStatus shouldBe Some(Success)
      }

      s"skip recovery of ETMP relationship but still return FoundAndCopied if RelationshipCopyRecord exists " +
        s"with syncToETMPStatus = $status and syncToESStatus = None " +
        s"and recovery of this relationship is already in progress" in {
          val record = defaultRecord.copy(syncToETMPStatus = status, syncToESStatus = None)
          await(relationshipCopyRepository.create(record))

          val auditData = new AuditData()

          ninoExists()
          partialAuthDoesNotExist()
          cesaRelationshipExists()
          relationshipWillBeCreated(mtdItEnrolmentKey)

          val maybeCheck: Option[CheckAndCopyResult] = await(
            lockService.recoveryLock(arn, mtdItEnrolmentKey) {
              relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)
            }
          )

          maybeCheck.value shouldBe FoundButLockedCouldNotCopy

          verifyEtmpRecordNotCreated()
          val auditDetails = verifyAuditEventSent()
          auditDetails.get("etmpRelationshipCreated") shouldBe None
          await(relationshipCopyRepository.findBy(arn, mtdItEnrolmentKey)).value.syncToETMPStatus shouldBe status
        }
    }
    // We ignore the RelationshipCopyRecord if there is no relationship in CESA as a failsafe in case we have made a logic error.
    // However we will probably need to change this when we implement recovery for relationships that were created explicitly (i.e. not copied from CESA).
    needsRetryStatuses.foreach { status =>
      s"not create ETMP relationship if no relationship currently exists in CESA and there is no PartialAuth invitation" +
        s"even if RelationshipCopyRecord exists with syncToETMPStatus = $status and syncToESStatus = None" in {
          val auditData = new AuditData()

          ninoExists()
          partialAuthDoesNotExist()
          cesaRelationshipDoesNotExist()

          val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)
          await(check) shouldBe NotFound

          verifyEtmpRecordNotCreated()
        }
    }

    "not create ETMP or ES relationship if RelationshipCopyRecord already contains the matching CESA references" in {
      val auditData = new AuditData()

      val record = defaultRecord.copy(
        arn = arn2.value,
        syncToETMPStatus = Some(Success),
        syncToESStatus = Some(Success)
      )
      await(relationshipCopyRepository.create(record))

      ninoExists()
      partialAuthDoesNotExist()
      cesaRelationshipExists()

      val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)

      await(check) shouldBe AlreadyCopiedDidNotCheck

      verifyEsRecordNotCreated()
      verifyEtmpRecordNotCreated()
    }

    needsRetryStatuses.filterNot(s => s.contains(InProgress) || s.contains(InProgress)) foreach { status =>
      s"create ES relationship (only) and return FoundAndCopied if RelationshipCopyRecord exists " +
        s"with syncToETMPStatus = Success and syncToESStatus = $status" in {
          val record = defaultRecord.copy(syncToETMPStatus = Some(Success), syncToESStatus = status)
          when(deleteRecordRepository.create(any[DeleteRecord])).thenReturn(Future.successful(Done))
          when(deleteRecordRepository.remove(any[Arn], any[EnrolmentKey])).thenReturn(Future.successful(1))
          when(agentUserService.getAgentAdminAndSetAuditData(any[Arn])(using any[RequestHeader], any[AuditData])).thenReturn(
            Future.successful(agentUserForAsAgent)
          )
          when(agentUserService.getAgentAdminAndSetAuditData(any[Arn])(using any[RequestHeader], any[AuditData])).thenReturn(
            Future.successful(agentUserForAsAgent)
          )
          sendCreateRelationshipAuditEvent()()
          deleteSameAgentOtherItsaService()

          await(relationshipCopyRepository.create(record))
          val auditData = new AuditData()

          ninoExists()
          partialAuthDoesNotExist()
          arnExistsForGroupId()
          previousRelationshipWillBeRemoved(mtdItEnrolmentKey)
          cesaRelationshipExists()
          relationshipWillBeCreated(mtdItEnrolmentKey)

          val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)

          await(check) shouldBe FoundAndCopied

          verifyEsRecordCreated()
          verifyEtmpRecordNotCreated()
          val auditDetails = verifyAuditEventSent()
          auditDetails.get("etmpRelationshipCreated") shouldBe None
          auditDetails("enrolmentDelegated") shouldBe true
          await(relationshipCopyRepository.findBy(arn, mtdItEnrolmentKey)).value.syncToESStatus shouldBe Some(Success)
        }

      s"skip recovery of ES relationship and return FoundButLockedCouldNotCopy if RelationshipCopyRecord exists " +
        s"with syncToETMPStatus = $status and syncToESStatus = None " +
        s"and recovery of this relationship is already in progress" in {
          val record = defaultRecord.copy(syncToETMPStatus = Some(Success), syncToESStatus = status)
          await(relationshipCopyRepository.create(record))
          val auditData = new AuditData()

          ninoExists()
          partialAuthDoesNotExist()
          cesaRelationshipExists()
          relationshipWillBeCreated(mtdItEnrolmentKey)

          val maybeCheck = await(
            lockService.recoveryLock(arn, mtdItEnrolmentKey) {
              relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)
            }
          )

          maybeCheck.value shouldBe FoundButLockedCouldNotCopy

          verifyEtmpRecordNotCreated()
          verifyEsRecordNotCreated()
          val auditDetails = verifyAuditEventSent()
          auditDetails.get("etmpRelationshipCreated") shouldBe None
          auditDetails.get("enrolmentDelegated") shouldBe None
          await(relationshipCopyRepository.findBy(arn, mtdItEnrolmentKey)).value.syncToESStatus shouldBe status
        }
    }

    needsRetryStatuses.foreach { status =>
      s"not create ES relationship if no relationship currently exists in CESA and no AltItsa invitation " +
        s"even if RelationshipCopyRecord exists with syncToETMPStatus = Success and syncToESStatus = $status" in {
          val auditData = new AuditData()

          ninoExists()
          partialAuthDoesNotExist()
          cesaRelationshipDoesNotExist()

          val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)
          await(check) shouldBe NotFound

          verifyEsRecordNotCreated()
          verifyEtmpRecordNotCreated()
        }
    }

    needsRetryStatuses.foreach { status =>
      s"create ETMP relationship (only) and return FoundAndCopied if RelationshipCopyRecord exists " +
        s"with syncToETMPStatus = $status and syncToESStatus = Success " +
        s"even though we don't expect this to happen because we always create the ETMP record first" in {
          val record = defaultRecord.copy(syncToETMPStatus = status, syncToESStatus = Some(Success))
          await(relationshipCopyRepository.create(record))

          val auditData = new AuditData()

          ninoExists()
          partialAuthDoesNotExist()
          cesaRelationshipExists()
          relationshipWillBeCreated(mtdItEnrolmentKey)
          sendCreateRelationshipAuditEvent()()
          deleteSameAgentOtherItsaService()

          val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)

          await(check) shouldBe FoundAndCopied

          verifyEsRecordNotCreated()
          verifyEtmpRecordCreated()
          val auditDetails = verifyAuditEventSent()
          auditDetails("etmpRelationshipCreated") shouldBe true
          auditDetails.get("enrolmentDelegated") shouldBe None
          await(relationshipCopyRepository.findBy(arn, mtdItEnrolmentKey)).value.syncToETMPStatus shouldBe Some(Success)
        }
    }

    // We ignore the RelationshipCopyRecord if there is no relationship in CESA as a failsafe in case we have made a logic error.
    // However we will probably need to change this when we implement recovery for relationships that were created explicitly (i.e. not copied from CESA).
    needsRetryStatuses.foreach { status =>
      s"not create ES relationship if no relationship currently exists in CESA (and no AltItsa invitation found)" +
        s"even if RelationshipCopyRecord exists with syncToETMPStatus = $status and syncToESStatus = Success" in {
          val record = defaultRecord.copy(syncToETMPStatus = status, syncToESStatus = Some(Success))
          await(relationshipCopyRepository.create(record))

          val auditData = new AuditData()

          ninoExists()
          partialAuthDoesNotExist()
          cesaRelationshipDoesNotExist()

          val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)
          await(check) shouldBe NotFound

          verifyEsRecordNotCreated()
          verifyEtmpRecordNotCreated()
        }
    }

    s"not create relationship if Partialauth is for $HMRCMTDITSUPP but the request is for $HMRCMTDIT" in {
      val auditData = new AuditData()

      ninoExists()
      partialAuthExists(HMRCMTDITSUPP)

      val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)
      await(check) shouldBe NotFound

      verifyEsRecordNotCreated()
      verifyEtmpRecordNotCreated()
    }

    "return Upstream5xxResponse, if the mapping service is unavailable" in {
      val auditData = new AuditData()

      ninoExists()
      partialAuthDoesNotExist()
      mappingServiceUnavailable()

      val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)

      an[UpstreamErrorResponse] should be thrownBy await(check)
      verifyEsRecordNotCreated()
      verifyEtmpRecordNotCreated()
    }

    "not create ETMP or ES relationship if RelationshipCopyRecord exists with syncToETMPStatus = Success and syncToESStatus = Success" in {
      val record = defaultRecord.copy(syncToETMPStatus = Some(Success), syncToESStatus = Some(Success))
      await(relationshipCopyRepository.create(record))

      val auditData = new AuditData()

      ninoExists()
      partialAuthDoesNotExist()
      cesaRelationshipExists()
      relationshipWillBeCreated(mtdItEnrolmentKey)

      val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)

      val checkAndCopyResult = await(check)
      checkAndCopyResult shouldBe AlreadyCopiedDidNotCheck
      checkAndCopyResult.grantAccess shouldBe false

      verifyEsRecordNotCreated()
      verifyEtmpRecordNotCreated()
    }

    "not createES relationship if RelationshipCopyRecord exists syncToESStatus is In Progress because we can't tell " +
      "whether the ES copy happened successfully but the the status update failed e.g. due to a container kill and in " +
      "that case we would be re-copying a relationship that has been removed in ES. It is more important that we never " +
      "copy to ES twice than that the synch works!" in {
        val record = defaultRecord.copy(syncToETMPStatus = Some(Success), syncToESStatus = Some(InProgress))
        await(relationshipCopyRepository.create(record))

        val auditData = new AuditData()

        ninoExists()
        partialAuthDoesNotExist()
        cesaRelationshipExists()
        relationshipWillBeCreated(mtdItEnrolmentKey)

        val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)

        val checkAndCopyResult = await(check)
        checkAndCopyResult shouldBe AlreadyCopiedDidNotCheck
        checkAndCopyResult.grantAccess shouldBe false

        verifyEsRecordNotCreated()
        verifyEtmpRecordNotCreated()
      }

    "allow only a single request at a time to create a relationship for MTD-IT i.e. apply a lock on the first request before creating " +
      "a relationshipCopyRecord and return FoundButLockedCouldNotCopy to any request that may arrive while copy across is in progress" in {
        val auditData = new AuditData()

        ninoExists()
        partialAuthDoesNotExist()
        cesaRelationshipExists()

        val check = await(
          lockService.recoveryLock(arn, mtdItEnrolmentKey) {
            relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)
          }
        )

        check.value shouldBe FoundButLockedCouldNotCopy

        verifyEtmpRecordNotCreated()
        verifyEsRecordNotCreated()

        await(relationshipCopyRepository.findBy(arn, mtdItEnrolmentKey)) shouldBe None
      }

    "create relationship when there is no legacy relationship in CESA but there is a alt-itsa authorisation in place." in {
      val auditData = new AuditData()

      ninoExists()
      partialAuthExists(HMRCMTDIT)
      adminUserExistsForArn()
      previousRelationshipWillBeRemoved(mtdItEnrolmentKey)
      relationshipWillBeCreated(mtdItEnrolmentKey)
      partialAuthDeleted(HMRCMTDIT)
      partialAuthStatusUpdatedToAccepted(HMRCMTDIT)
      sendCreateRelationshipAuditEvent()()
      deleteSameAgentOtherItsaService()

      val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)
      await(check) shouldBe AltItsaCreateRelationshipSuccess(HMRCMTDIT)
    }

    "create relationship when there is an alt-itsa authorisation in place for SUPP agent type. " in {
      val auditData = new AuditData()

      ninoExists()
      partialAuthExists(HMRCMTDITSUPP)
      adminUserExistsForArn()
      relationshipWillBeCreated(mtdItSuppEnrolmentKey)
      partialAuthDeleted(HMRCMTDITSUPP)
      partialAuthStatusUpdatedToAccepted(HMRCMTDITSUPP)
      sendCreateRelationshipAuditEvent()()
      deleteSameAgentOtherItsaService()

      val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItSuppEnrolmentKey)(using request, auditData)
      await(check) shouldBe AltItsaCreateRelationshipSuccess(HMRCMTDITSUPP)
    }
  }

  "lookupCesaForOldRelationship" should {
    "return Upstream5xxResponse, if the mapping service is unavailable" in {
      val auditData = new AuditData()

      mappingServiceUnavailable()
      val check = relationshipsService.lookupCesaForOldRelationship(arn, NinoWithoutSuffix(nino.value))(using request, auditData)

      an[UpstreamErrorResponse] should be thrownBy await(check)
      verifyEsRecordNotCreated()
      verifyEtmpRecordNotCreated()
    }
  }

  "checkForOldRelationshipAndCopy should return CopyRelationshipNotEnabled" when {

    "the copy-relationship.mtd-it feature switch is disabled and tax enrolment is MTD IT" in {

      when(servicesConfig.getBoolean(eqs("features.copy-relationship.mtd-it"))).thenReturn(false)
      when(servicesConfig.getString(any[String])).thenReturn("")
      val appConfig: AppConfig = new AppConfig(configuration, servicesConfig)

      val relationshipCopyRepository = mock[RelationshipCopyRecordRepository]
      val lockService = mock[MongoLockService]
      val auditData = new AuditData()

      val relationshipsService =
        new CheckAndCopyRelationshipsService(
          hipConnector,
          des,
          mapping,
          relationshipCopyRepository,
          new CreateRelationshipsService(
            es,
            hipConnector,
            relationshipCopyRepository,
            lockService,
            auditService,
            deleteRecordRepository,
            agentUserService,
            aucdConnector,
            appConfig
          ),
          partialAuthRepository,
          invitationsRepository,
          itsaDeauthAndCleanupService,
          auditService,
          appConfig
        )

      val check = relationshipsService.checkForOldRelationshipAndCopy(arn, mtdItEnrolmentKey)(using request, auditData)

      await(check) shouldBe CopyRelationshipNotEnabled

      verifyNoInteractions(
        des,
        mapping,
        relationshipCopyRepository,
        lockService,
        auditService,
        es
      )
    }
  }

  "checkForOldRelationshipAndCopy should return CheckAndCopyNotImplemented" when {

    "the tax enrolment is MTD VAT" in {
      val relationshipCopyRepository = mock[RelationshipCopyRecordRepository]
      val lockService = mock[MongoLockService]
      val auditData = new AuditData()

      val relationshipsService =
        new CheckAndCopyRelationshipsService(
          hipConnector,
          des,
          mapping,
          relationshipCopyRepository,
          new CreateRelationshipsService(
            es,
            hipConnector,
            relationshipCopyRepository,
            lockService,
            auditService,
            deleteRecordRepository,
            agentUserService,
            aucdConnector,
            appConfig
          ),
          partialAuthRepository,
          invitationsRepository,
          itsaDeauthAndCleanupService,
          auditService,
          appConfig
        )

      val check = relationshipsService.checkForOldRelationshipAndCopy(arn, vatEnrolmentKey)(using request, auditData)

      await(check) shouldBe CheckAndCopyNotImplemented

      verifyNoInteractions(
        des,
        mapping,
        relationshipCopyRepository,
        lockService,
        auditService,
        es
      )
    }
  }

  private def cesaRelationshipDoesNotExist(): OngoingStubbing[Future[Seq[SaAgentReference]]] = {
    when(hipConnector.getNinoFor(eqs(mtdItId))(using any[RequestHeader]())).thenReturn(Future successful Some(NinoWithoutSuffix(nino.value)))
    when(des.getClientSaAgentSaReferences(eqs(NinoWithoutSuffix(nino.value)))(using any[RequestHeader]())).thenReturn(Future successful Seq())
    when(mapping.getSaAgentReferencesFor(eqs(arn))(using any[RequestHeader]())).thenReturn(Future successful Seq())
  }

  private def mappingServiceUnavailable(): OngoingStubbing[Future[Seq[SaAgentReference]]] = {
    when(hipConnector.getNinoFor(eqs(mtdItId))(using any[RequestHeader]())).thenReturn(Future successful Some(NinoWithoutSuffix(nino.value)))
    when(des.getClientSaAgentSaReferences(eqs(NinoWithoutSuffix(nino.value)))(using any[RequestHeader]())).thenReturn(
      Future successful Seq(saAgentRef)
    )
    when(mapping.getSaAgentReferencesFor(eqs(arn))(using any[RequestHeader]())).thenReturn(
      Future failed
        UpstreamErrorResponse(
          "Error, no response",
          502,
          502
        )
    )
  }

  private def ninoExists(): OngoingStubbing[Future[Option[NinoWithoutSuffix]]] = when(
    hipConnector.getNinoFor(eqs(mtdItId))(using any[RequestHeader]())
  ).thenReturn(Future successful Some(testNino))

  private def partialAuthExists(service: String): OngoingStubbing[Future[Option[PartialAuthRelationship]]] = when(
    partialAuthRepository.findActiveForAgent(eqs(testNino), eqs(arn))
  ).thenReturn(
    Future.successful(
      Some(
        PartialAuthRelationship(
          Instant.now(),
          arn.value,
          service,
          nino.value,
          active = true,
          Instant.now()
        )
      )
    )
  )

  private def partialAuthDeleted(service: String): OngoingStubbing[Future[Boolean]] = when(
    partialAuthRepository.deleteActivePartialAuth(
      eqs(service),
      eqs(NinoWithoutSuffix(nino.value)),
      eqs(arn)
    )
  ).thenReturn(Future.successful(true))

  private def partialAuthStatusUpdatedToAccepted(service: String): OngoingStubbing[Future[Boolean]] = when(
    invitationsRepository.updatePartialAuthToAcceptedStatus(
      eqs(arn),
      eqs(service),
      eqs(NinoWithoutSuffix(nino.value))
    )
  ).thenReturn(Future.successful(true))

  private def partialAuthDoesNotExist(): OngoingStubbing[Future[Option[PartialAuthRelationship]]] = when(
    partialAuthRepository.findActiveForAgent(eqs(testNino), eqs(arn))
  ).thenReturn(Future.successful(None))

  private def cesaRelationshipExists(): OngoingStubbing[Future[Seq[SaAgentReference]]] = {
    when(hipConnector.getNinoFor(eqs(mtdItId))(using any[RequestHeader]())).thenReturn(Future successful Some(testNino))
    when(des.getClientSaAgentSaReferences(eqs(testNino))(using any[RequestHeader]())).thenReturn(
      Future successful Seq(saAgentRef)
    )
    when(mapping.getSaAgentReferencesFor(eqs(arn))(using any[RequestHeader]())).thenReturn(Future successful Seq(saAgentRef))
  }

  private def adminUserExistsForArn(): OngoingStubbing[Future[Either[String, AgentUser]]] = when(
    agentUserService.getAgentAdminAndSetAuditData(eqs(arn))(using any[RequestHeader](), any[AuditData])
  ).thenReturn(Future.successful(agentUserForAsAgent))

  private def arnExistsForGroupId(): OngoingStubbing[Future[Option[Arn]]] = {
    when(es.getAgentReferenceNumberFor(eqs("foo"))(using any[RequestHeader]())).thenReturn(
      Future.successful(Some(Arn("fooArn")))
    )
    when(es.getAgentReferenceNumberFor(eqs("bar"))(using any[RequestHeader]())).thenReturn(
      Future.successful(Some(Arn("barArn")))
    )
  }

  private def previousRelationshipWillBeRemoved(enrolmentKey: EnrolmentKey): OngoingStubbing[Future[Done]] = {
    when(es.getDelegatedGroupIdsFor(eqs(enrolmentKey))(using any[RequestHeader]())).thenReturn(Future.successful(Set("foo")))
    when(es.getAgentReferenceNumberFor(eqs("foo"))(using any[RequestHeader]())).thenReturn(Future.successful(Some(arn)))
    when(deleteRecordRepository.create(any[DeleteRecord])).thenReturn(Future.successful(Done))
    when(es.deallocateEnrolmentFromAgent(eqs("foo"), eqs(enrolmentKey))(using any[RequestHeader]())).thenReturn(
      Future.successful(Done)
    )
  }

  private def relationshipWillBeCreated(enrolmentKey: EnrolmentKey): OngoingStubbing[Future[Unit]] = {
    when(hipConnector.createAgentRelationship(eqs(enrolmentKey), eqs(arn))(using any[RequestHeader]())).thenReturn(
      Future.successful(Some(RegistrationRelationshipResponse("processing date")))
    )
    when(
      es.allocateEnrolmentToAgent(
        eqs(agentGroupId),
        eqs(agentUserId),
        eqs(enrolmentKey),
        eqs(agentCodeForAsAgent)
      )(using any[RequestHeader]())
    ).thenReturn(Future.successful(Done))
    when(aucdConnector.cacheRefresh(eqs(arn))(using any[RequestHeader]())).thenReturn(Future successful ())
  }

  private def sendCreateRelationshipAuditEvent()(): OngoingStubbing[Future[Unit]] = when(
    auditService.sendCreateRelationshipAuditEvent()(using any[RequestHeader](), any[AuditData])
  ).thenReturn(Future.successful(()))

  private def deleteSameAgentOtherItsaService(): OngoingStubbing[Future[Boolean]] = when(
    itsaDeauthAndCleanupService.deleteSameAgentRelationship(
      any[String],
      eqs(arn.value),
      eqs(Some(mtdItId.value)),
      eqs(testNino.value),
      any[Instant]
    )(using any[RequestHeader](), any[CurrentUser])
  ).thenReturn(Future.successful(true))

  def verifyEtmpRecordCreated(): Future[Option[RegistrationRelationshipResponse]] =
    verify(hipConnector).createAgentRelationship(eqs(mtdItEnrolmentKey), eqs(arn))(using any[RequestHeader]())

  def verifyEtmpRecordNotCreated(): Future[Option[RegistrationRelationshipResponse]] =
    verify(hipConnector, never()).createAgentRelationship(eqs(mtdItEnrolmentKey), eqs(arn))(using any[RequestHeader]())

  def verifyEsRecordCreated(): Future[Done] =
    verify(es).allocateEnrolmentToAgent(
      eqs(agentGroupId),
      eqs(agentUserId),
      eqs(mtdItEnrolmentKey),
      eqs(agentCodeForAsAgent)
    )(using any[RequestHeader]())

  def verifyEsRecordNotCreated(): Future[Done] =
    verify(es, never()).allocateEnrolmentToAgent(
      eqs(agentUserId),
      eqs(agentGroupId),
      eqs(mtdItEnrolmentKey),
      eqs(agentCodeForAsAgent)
    )(using any[RequestHeader]())

  def verifyAuditEventSent(): Map[String, Any] = {
    val auditDataCaptor = ArgumentCaptor.forClass(classOf[AuditData])
    verify(auditService).sendCheckCesaAndPartialAuthAuditEvent()(using any[RequestHeader](), auditDataCaptor.capture())
    val auditData: AuditData = auditDataCaptor.getValue
    val auditDetails = auditData.getDetails
    auditDetails("saAgentRef") shouldBe saAgentRef.value
    auditDetails("cesaRelationship") shouldBe true
    auditDetails("nino") shouldBe testNino
    auditDetails
  }

}
