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

package uk.gov.hmrc.agentclientrelationships.controllers

import org.mongodb.scala.ObservableFuture

import com.github.tomakehurst.wiremock.client.WireMock.aResponse
import com.github.tomakehurst.wiremock.client.WireMock.containing
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.stubFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.stubbing.Scenario
import play.api.i18n.Lang
import play.api.i18n.Langs
import play.api.i18n.MessagesApi
import play.api.test.Helpers.NO_CONTENT
import play.api.test.FakeRequest
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.Vat
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.VatSupp
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Vrn
import uk.gov.hmrc.agentclientrelationships.repository.DeleteRecordRepository
import uk.gov.hmrc.agentclientrelationships.repository.SyncStatus
import uk.gov.hmrc.agentclientrelationships.audit.AgentClientRelationshipEvent
import uk.gov.hmrc.agentclientrelationships.model.Accepted
import uk.gov.hmrc.agentclientrelationships.model.DeAuthorised
import uk.gov.hmrc.agentclientrelationships.model.EmailInformation
import uk.gov.hmrc.agentclientrelationships.model.Expired
import uk.gov.hmrc.agentclientrelationships.model.Invitation
import uk.gov.hmrc.agentclientrelationships.model.PartialAuth
import uk.gov.hmrc.agentclientrelationships.model.PartialAuthRelationship
import uk.gov.hmrc.agentclientrelationships.model.Pending
import uk.gov.hmrc.agentclientrelationships.repository.InvitationsRepository
import uk.gov.hmrc.agentclientrelationships.repository.PartialAuthRepository
import uk.gov.hmrc.agentclientrelationships.services.EmailService
import uk.gov.hmrc.agentclientrelationships.stubs.AfiRelationshipStub
import uk.gov.hmrc.agentclientrelationships.stubs.AucdStubs
import uk.gov.hmrc.agentclientrelationships.stubs.AuthStub
import uk.gov.hmrc.agentclientrelationships.stubs.DataStreamStub
import uk.gov.hmrc.agentclientrelationships.stubs.EmailStubs
import uk.gov.hmrc.agentclientrelationships.stubs.EnrolmentStoreProxyStubs
import uk.gov.hmrc.agentclientrelationships.stubs.HipStub
import uk.gov.hmrc.agentclientrelationships.stubs.RelationshipStubs
import uk.gov.hmrc.agentclientrelationships.stubs.UsersGroupsSearchStubs
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.CgtTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.IrvTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.ItsaSuppTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.ItsaTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.TaxRegimeTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.TestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.VatTestData

import uk.gov.hmrc.mongo.lock.Lock

import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import scala.concurrent.ExecutionContext

class InvitationAcceptControllerISpec
extends BaseISpec
with HipStub
with EmailStubs {

  val invitationRepo: InvitationsRepository = app.injector.instanceOf[InvitationsRepository]
  val partialAuthRepository: PartialAuthRepository = app.injector.instanceOf[PartialAuthRepository]
  val messagesApi: MessagesApi = app.injector.instanceOf[MessagesApi]
  val langs: Langs = app.injector.instanceOf[Langs]
  given lang: Lang = langs.availables.head
  val dateFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMMM uuuu", Locale.UK)
  given executionContext: ExecutionContext = app.injector.instanceOf[ExecutionContext]

  def getRequestPath(invitationId: String): String = s"/agent-client-relationships/authorisation-response/accept/$invitationId"

  def pendingInvitation(regimeData: TaxRegimeTestData): Invitation = Invitation
    .createNew(
      TestData.arn.value,
      regimeData.service,
      regimeData.suppliedClientId,
      "Erling Haal",
      "testAgentName",
      "agent@email.com",
      LocalDate.now(),
      Some("personal")
    )

  def testEmail(regimeData: TaxRegimeTestData) = EmailInformation(
    to = Seq("agent@email.com"),
    templateId = "client_accepted_authorisation_request",
    parameters = Map(
      "agencyName" -> "testAgentName",
      "clientName" -> "Erling Haal",
      "expiryDate" -> LocalDate.now().format(dateFormatter),
      "service" -> messagesApi(s"service.${regimeData.service.id}")
    )
  )

  "VAT supporting invitation emails" should {
    "use the existing VAT wording in the acceptance, rejection and expiry templates" in {
      val invitation = Invitation.createNew(
        TestData.arn.value,
        VatSupp,
        Vrn("101747641"),
        "Test Client",
        "Test Agent",
        "agent@example.com",
        LocalDate.parse("2026-12-31"),
        Some("business")
      )
      val service = app.injector.instanceOf[EmailService]
      val expected = EmailInformation(
        to = Seq(invitation.agencyEmail),
        templateId = "client_accepted_authorisation_request",
        parameters = Map(
          "agencyName" -> invitation.agencyName,
          "clientName" -> invitation.clientName,
          "expiryDate" -> "31 December 2026",
          "service" -> "manage their Making Tax Digital for VAT."
        )
      )
      val expired = expected.copy(templateId = "client_expired_authorisation_request")
      val rejected = expected.copy(templateId = "client_rejected_authorisation_request")
      Seq(
        expected,
        expired,
        rejected
      ).foreach(EmailStubs.givenEmailSent(_))

      service.sendAcceptedEmail(invitation, isAltItsa = false).futureValue shouldBe true
      service.sendExpiredEmail(invitation).futureValue shouldBe true
      service.sendRejectedEmail(invitation).futureValue shouldBe true
    }
  }

  "accepting standard VAT after rollback" should {
    "remove the same agent's old supporting role when it exists only in HIP" in {
      app.injector.instanceOf[AppConfig].vatSupportingEnrolmentEnabled shouldBe false
      val arn = TestData.arn
      val vrn = Vrn("101747641")
      val invitation = pendingInvitation(VatTestData)
      val mainEnrolment = EnrolmentKey(Vat, vrn)
      val supportingEnrolment = EnrolmentKey(VatSupp, vrn)
      invitation.suppliedClientId shouldBe vrn.value
      invitationRepo.collection.insertOne(invitation).toFuture().futureValue
      val path = getRequestPath(invitation.invitationId)

      AuthStub.givenAuthorisedAsVatClient(FakeRequest("PUT", path), vrn)
      RelationshipStubs.givenPrincipalAgentUser(arn, TestData.groupId)
      RelationshipStubs.givenDelegatedGroupIdsNotExistFor(supportingEnrolment)
      RelationshipStubs.givenDelegatedGroupIdsNotExistFor(mainEnrolment)
      HipStub.getActiveRelationshipsViaClient(
        vrn,
        arn,
        authProfile = "VATCS001"
      )
      HipStub.givenAgentCanBeDeallocated(vrn, arn)
      HipStub.givenAgentCanBeAllocated(vrn, arn)
      UsersGroupsSearchStubs.givenGroupInfo(TestData.groupId, TestData.agentCode)
      UsersGroupsSearchStubs.givenAdminUser(TestData.groupId, TestData.adminUser)
      EnrolmentStoreProxyStubs.givenEnrolmentAllocationSucceeds(
        TestData.groupId,
        TestData.adminUser,
        mainEnrolment,
        TestData.agentCode
      )
      EnrolmentStoreProxyStubs.givenUpdateEnrolmentFriendlyNameResponse(
        TestData.groupId,
        mainEnrolment.tag,
        NO_CONTENT
      )
      AucdStubs.givenCacheRefresh(arn)

      doAgentPutRequest(path).status shouldBe NO_CONTENT

      HipStub.verifyAgentDeallocationCalled(vrn, arn)
      HipStub.verifyAgentCanBeAllocatedCalled(vrn, arn)
      EnrolmentStoreProxyStubs.verifyNoEnrolmentHasBeenDeallocated()
      invitationRepo.findOneById(invitation.invitationId).futureValue.get.status shouldBe Accepted
    }
  }

  "accepting a VAT supporting invitation created before rollback" should {
    "return SERVICE_NOT_SUPPORTED and leave the invitation pending" in {
      app.injector.instanceOf[AppConfig].vatSupportingEnrolmentEnabled shouldBe false
      val vrn = Vrn("101747641")
      val invitation = Invitation.createNew(
        TestData.arn.value,
        VatSupp,
        vrn,
        "Test Client",
        "Test Agent",
        "agent@example.com",
        LocalDate.now(),
        Some("business")
      )
      invitationRepo.collection.insertOne(invitation).toFuture().futureValue
      val path = getRequestPath(invitation.invitationId)
      AuthStub.givenAuthorisedAsVatClient(FakeRequest("PUT", path), vrn)

      val response = doAgentPutRequest(path)

      response.status shouldBe 422
      (response.json \ "code").as[String] shouldBe "SERVICE_NOT_SUPPORTED"
      invitationRepo.findOneById(invitation.invitationId).futureValue.get.status shouldBe Pending
    }
  }

  TestData.services.foreach { regimeData =>
    s"PUT /agent-client-relationships/authorisation-response/accept/:invitationId" +
      s" for ${regimeData.service.id} and ${regimeData.suppliedClientId.value}" should {
        def genericStubs() = {
          // Lookup clientId if different from suppliedClientId
          regimeData.clientIdLookupStubs()

          // Lookup for secondary enrolment identifier if needed
          regimeData.clientKnownFactCheckStubs()

          // Remove existing relationships for supporting services if needed
          regimeData.supportingService.foreach { supp =>
            val suppEnrolment = regimeData.enrolment.copy(service = supp.id)
            HipStub.givenAgentCanBeDeallocated(regimeData.clientId, TestData.arn)
            RelationshipStubs.givenPrincipalAgentUser(TestData.arn, TestData.groupId)
            RelationshipStubs.givenDelegatedGroupIdsExistFor(suppEnrolment, Set(TestData.groupId))
            RelationshipStubs.givenEnrolmentDeallocationSucceeds(TestData.groupId, suppEnrolment)
          }

          if (regimeData.service == Vat)
            RelationshipStubs.givenDelegatedGroupIdsNotExistFor(regimeData.enrolment.copy(service = VatSupp.id))

          // Fetch agent details
          RelationshipStubs.givenPrincipalAgentUser(TestData.arn, TestData.groupId)
          UsersGroupsSearchStubs.givenGroupInfo(TestData.groupId, TestData.agentCode)
          UsersGroupsSearchStubs.givenAdminUser(TestData.groupId, TestData.adminUser)
        }
        "return 201 when client accepts invitation successfully when authorised for someone else" in {
          // Authorised as client
          regimeData.clientAuthStubs()

          genericStubs()

          // Create ETMP relationship
          HipStub.givenAgentCanBeAllocated(regimeData.clientId, TestData.arn)

          // Check existing EACD relationship with other agent and remove
          if (!regimeData.multipleAgents) {
            RelationshipStubs.givenDelegatedGroupIdsExistFor(regimeData.enrolment, Set(TestData.groupId2))
            RelationshipStubs.givenEnrolmentExistsForGroupId(TestData.groupId2, RelationshipStubs.agentEnrolmentKey(TestData.arn))
            RelationshipStubs.givenEnrolmentDeallocationSucceeds(TestData.groupId2, regimeData.enrolment)
          }

          // Create EACD relationship
          EnrolmentStoreProxyStubs.givenEnrolmentAllocationSucceeds(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode
          )

          EnrolmentStoreProxyStubs.givenUpdateEnrolmentFriendlyNameResponse(
            TestData.groupId,
            regimeData.enrolment.tag,
            NO_CONTENT
          )
          AucdStubs.givenCacheRefresh(TestData.arn)
          EmailStubs.givenEmailSent(testEmail(regimeData))

          val invitation = pendingInvitation(regimeData)
          invitationRepo.collection.insertOne(invitation).toFuture().futureValue

          val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
          result.status shouldBe 204

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
          invitations.size shouldBe 1
          invitations.head.status shouldBe Accepted

          // ETMP relationship created
          HipStub.verifyAgentCanBeAllocatedCalled(regimeData.clientId, TestData.arn)

          // EACD relationship created
          EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode
          )

          EmailStubs.verifyInvitationEmailInfoSent(testEmail(regimeData))
          DataStreamStub.verifyRespondToInvitationAuditSent(
            getRequestPath(invitation.invitationId),
            invitations.head,
            accepted = true,
            isStride = false,
            Some(regimeData.enrolment)
          )
        }

        "return 201 when client accepts invitation successfully" in {
          // Authorised as client
          regimeData.clientAuthStubs()

          genericStubs()

          // Create ETMP relationship
          HipStub.givenAgentCanBeAllocated(regimeData.clientId, TestData.arn)

          // Check existing EACD relationship with other agent
          if (!regimeData.multipleAgents) {
            RelationshipStubs.givenDelegatedGroupIdsNotExistFor(regimeData.enrolment)
          }

          // Create EACD relationship
          EnrolmentStoreProxyStubs.givenEnrolmentAllocationSucceeds(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode
          )

          EnrolmentStoreProxyStubs.givenUpdateEnrolmentFriendlyNameResponse(
            TestData.groupId,
            regimeData.enrolment.tag,
            NO_CONTENT
          )
          AucdStubs.givenCacheRefresh(TestData.arn)
          EmailStubs.givenEmailSent(testEmail(regimeData))

          val invitation = pendingInvitation(regimeData)
          invitationRepo.collection.insertOne(invitation).toFuture().futureValue

          val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
          result.status shouldBe 204

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
          invitations.size shouldBe 1
          invitations.head.status shouldBe Accepted

          // ETMP relationship created
          HipStub.verifyAgentCanBeAllocatedCalled(regimeData.clientId, TestData.arn)

          // EACD relationship created
          EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode
          )

          EmailStubs.verifyInvitationEmailInfoSent(testEmail(regimeData))
          DataStreamStub.verifyRespondToInvitationAuditSent(
            getRequestPath(invitation.invitationId),
            invitations.head,
            accepted = true,
            isStride = false,
            Some(regimeData.enrolment)
          )
        }

        "return 201 when stride accepts invitation successfully" in {
          // Authorised as stride
          AuthStub.givenUserIsAuthenticatedWithStride(STRIDE_ROLE, "strideId-983283")

          genericStubs()

          // Create ETMP relationship
          HipStub.givenAgentCanBeAllocated(regimeData.clientId, TestData.arn)

          // Check existing EACD relationship with other agent
          if (!regimeData.multipleAgents) {
            RelationshipStubs.givenDelegatedGroupIdsNotExistFor(regimeData.enrolment)
          }

          // Create EACD relationship
          EnrolmentStoreProxyStubs.givenEnrolmentAllocationSucceeds(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode
          )

          EnrolmentStoreProxyStubs.givenUpdateEnrolmentFriendlyNameResponse(
            TestData.groupId,
            regimeData.enrolment.tag,
            NO_CONTENT
          )
          AucdStubs.givenCacheRefresh(TestData.arn)
          EmailStubs.givenEmailSent(testEmail(regimeData))

          val invitation = pendingInvitation(regimeData)
          invitationRepo.collection.insertOne(invitation).toFuture().futureValue

          val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
          result.status shouldBe 204

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
          invitations.size shouldBe 1
          invitations.head.status shouldBe Accepted

          // ETMP relationship created
          HipStub.verifyAgentCanBeAllocatedCalled(regimeData.clientId, TestData.arn)

          // EACD relationship created
          EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode
          )

          EmailStubs.verifyInvitationEmailInfoSent(testEmail(regimeData))
          DataStreamStub.verifyRespondToInvitationAuditSent(
            getRequestPath(invitation.invitationId),
            invitations.head,
            accepted = true,
            isStride = true,
            Some(regimeData.enrolment)
          )
        }

        "return 403 when agent tries to accept invitation" in {
          // Authorised as agent
          AuthStub.givenUserIsSubscribedAgent(TestData.arn)

          // Lookup clientId if different from suppliedClientId
          regimeData.clientIdLookupStubs()

          // Lookup for secondary enrolment identifier if needed
          regimeData.clientKnownFactCheckStubs()

          val invitation = pendingInvitation(regimeData)
          invitationRepo.collection.insertOne(invitation).toFuture().futureValue

          val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
          result.status shouldBe 403

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
          invitations.size shouldBe 1
          invitations.head.status shouldBe Pending

          // ETMP relationship not created
          HipStub.verifyAgentCanBeAllocatedCalled(
            regimeData.clientId,
            TestData.arn,
            count = 0
          )

          // EACD relationship not created
          EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode,
            count = 0
          )

          DataStreamStub.verifyAuditRequestNotSent(AgentClientRelationshipEvent.RespondToInvitation)
        }

        "return 204 when invitation is already Accepted" in {
          // Authorised as client
          regimeData.clientAuthStubs()

          // Lookup clientId if different from suppliedClientId
          regimeData.clientIdLookupStubs()

          // Lookup for secondary enrolment identifier if needed
          regimeData.clientKnownFactCheckStubs()

          val invitation = pendingInvitation(regimeData)
          invitationRepo.collection.insertOne(invitation).toFuture().futureValue

          val acceptedInvitation =
            invitationRepo.updateStatus(
              invitationId = invitation.invitationId,
              status = Accepted
            ).futureValue

          val result = doAgentPutRequest(getRequestPath(acceptedInvitation.invitationId))
          result.status shouldBe 204

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
          invitations.size shouldBe 1
          invitations.head.status shouldBe Accepted

          // ETMP relationship not created
          HipStub.verifyAgentCanBeAllocatedCalled(
            regimeData.clientId,
            TestData.arn,
            count = 0
          )

          // EACD relationship not created
          EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode,
            count = 0
          )

          DataStreamStub.verifyAuditRequestNotSent(AgentClientRelationshipEvent.RespondToInvitation)
        }

        "return 500 when invitation is in an unexpected state" in {
          // Authorised as client
          regimeData.clientAuthStubs()

          // Lookup clientId if different from suppliedClientId
          regimeData.clientIdLookupStubs()

          // Lookup for secondary enrolment identifier if needed
          regimeData.clientKnownFactCheckStubs()

          val invitation = pendingInvitation(regimeData)
          invitationRepo.collection.insertOne(invitation).toFuture().futureValue

          val acceptedInvitation =
            invitationRepo.updateStatus(
              invitationId = invitation.invitationId,
              status = Expired
            ).futureValue

          val result = doAgentPutRequest(getRequestPath(acceptedInvitation.invitationId))
          result.status shouldBe 500

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
          invitations.size shouldBe 1
          invitations.head.status shouldBe Expired

          // ETMP relationship not created
          HipStub.verifyAgentCanBeAllocatedCalled(
            regimeData.clientId,
            TestData.arn,
            count = 0
          )

          // EACD relationship not created
          EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode,
            count = 0
          )

          DataStreamStub.verifyAuditRequestNotSent(AgentClientRelationshipEvent.RespondToInvitation)
        }

        "return 404 when invitation does not exist" in {
          // Authorised as client
          regimeData.clientAuthStubs()

          // Lookup clientId if different from suppliedClientId
          regimeData.clientIdLookupStubs()

          // Lookup for secondary enrolment identifier if needed
          regimeData.clientKnownFactCheckStubs()

          val result = doAgentPutRequest(getRequestPath("XX0XXXX000XXXX"))
          result.status shouldBe 404

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(arn.value).futureValue
          invitations.size shouldBe 0
        }

        "return 503 when client accepts invitation but EACD returns error" in {
          // Authorised as client
          regimeData.clientAuthStubs()

          genericStubs()

          // Create ETMP relationship
          HipStub.givenAgentCanBeAllocated(regimeData.clientId, TestData.arn)

          // Check existing EACD relationship with other agent
          if (!regimeData.multipleAgents) {
            RelationshipStubs.givenDelegatedGroupIdsNotExistFor(regimeData.enrolment)
          }

          // Create EACD relationship fails
          EnrolmentStoreProxyStubs.givenEnrolmentAllocationFailsWith(502)(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode
          )

          val invitation = pendingInvitation(regimeData)
          invitationRepo.collection.insertOne(invitation).toFuture().futureValue

          val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
          result.status shouldBe 502

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
          invitations.size shouldBe 1
          invitations.head.status shouldBe Pending

          // ETMP relationship created
          HipStub.verifyAgentCanBeAllocatedCalled(regimeData.clientId, TestData.arn)

          // EACD relationship created
          EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode
          )

          DataStreamStub.verifyAuditRequestNotSent(AgentClientRelationshipEvent.RespondToInvitation)
        }

        "return 502 when client accepts invitation but ETMP returns error" in {
          // Authorised as client
          regimeData.clientAuthStubs()

          genericStubs()

          // Create ETMP relationship fails
          HipStub.givenAgentCanNotBeAllocated(502)

          val invitation = pendingInvitation(regimeData)
          invitationRepo.collection.insertOne(invitation).toFuture().futureValue

          val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
          result.status shouldBe 502

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
          invitations.size shouldBe 1
          invitations.head.status shouldBe Pending

          // ETMP relationship created
          HipStub.verifyAgentCanBeAllocatedCalled(regimeData.clientId, TestData.arn)

          // EACD relationship created
          EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode,
            count = 0
          )

          DataStreamStub.verifyAuditRequestNotSent(AgentClientRelationshipEvent.RespondToInvitation)
        }
      }
  }

  s"PUT /agent-client-relationships/authorisation-response/accept/:invitationId" +
    s" for ITSA partial auth" should {
      Seq(ItsaTestData, ItsaSuppTestData).foreach { regimeData =>
        s"return 201 when client accepts a partial auth ${regimeData.service} invitation and ${regimeData.supportingService} relationship does not exist" in {
          // Authorised as client
          regimeData.clientAuthStubs()

          // Lookup clientId fails
          regimeData.clientIdLookupFailureStubs()

          EnrolmentStoreProxyStubs.givenUpdateEnrolmentFriendlyNameResponse(
            TestData.groupId,
            regimeData.enrolment.tag,
            NO_CONTENT
          )
          AucdStubs.givenCacheRefresh(TestData.arn)
          EmailStubs.givenEmailSent(testEmail(regimeData))

          val invitation = pendingInvitation(regimeData)
          invitationRepo.collection.insertOne(invitation).toFuture().futureValue

          val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
          result.status shouldBe 204

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
          invitations.size shouldBe 1
          invitations.head.status shouldBe PartialAuth

          val partialAuthInvitations: Option[PartialAuthRelationship] = partialAuthRepository.findActiveForAgent(TestData.nino, TestData.arn).futureValue
          partialAuthInvitations.size shouldBe 1
          partialAuthInvitations.head.active shouldBe true

          // ETMP relationship not created
          HipStub.verifyAgentCanBeAllocatedCalled(
            regimeData.clientId,
            TestData.arn,
            count = 0
          )

          // EACD relationship not created
          EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode,
            count = 0
          )

          EmailStubs.verifyInvitationEmailInfoSent(testEmail(regimeData))
          DataStreamStub.verifyRespondToInvitationAuditSent(
            getRequestPath(invitation.invitationId),
            invitations.head,
            accepted = true,
            isStride = false,
            Some(regimeData.partialAuthEnrolment)
          )
        }

        s"return 201 when client accepts a partial auth ${regimeData.service} invitation and ${regimeData.supportingService} relationship exists" in {
          // Authorised as client
          regimeData.clientAuthStubs()

          // Lookup clientId fails
          regimeData.clientIdLookupFailureStubs()

          EnrolmentStoreProxyStubs.givenUpdateEnrolmentFriendlyNameResponse(
            TestData.groupId,
            regimeData.enrolment.tag,
            NO_CONTENT
          )
          AucdStubs.givenCacheRefresh(TestData.arn)
          EmailStubs.givenEmailSent(testEmail(regimeData))

          // insert existing PartialAuth invitation
          invitationRepo.collection.insertOne(pendingInvitation(regimeData).copy(
            status = PartialAuth,
            service = regimeData.supportingService.get.id
          )).toFuture().futureValue

          // insert existing PartialAuth Repo
          partialAuthRepository
            .create(
              Instant.parse("2020-01-01T00:00:00.000Z"),
              TestData.arn,
              regimeData.supportingService.get.id,
              TestData.nino
            ).futureValue

          val invitation = pendingInvitation(regimeData)
          invitationRepo.collection.insertOne(invitation).toFuture().futureValue

          val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
          result.status shouldBe 204

          val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
          invitations.size shouldBe 2
          invitations.exists(_.status == PartialAuth) shouldBe true
          invitations.exists(_.status == DeAuthorised) shouldBe true

          val partialAuthInvitationsAccepted: Option[PartialAuthRelationship] =
            partialAuthRepository.findActive(
              regimeData.service.id,
              TestData.nino,
              TestData.arn
            ).futureValue
          partialAuthInvitationsAccepted.size shouldBe 1
          partialAuthInvitationsAccepted.head.active shouldBe true

          val partialAuthInvitationsDeAuth: Option[PartialAuthRelationship] =
            partialAuthRepository.findActive(
              regimeData.supportingService.get.id,
              TestData.nino,
              TestData.arn
            ).futureValue
          partialAuthInvitationsDeAuth.size shouldBe 0

          // ETMP relationship not created
          HipStub.verifyAgentCanBeAllocatedCalled(
            regimeData.clientId,
            TestData.arn,
            count = 0
          )

          // EACD relationship not created
          EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
            groupId = TestData.groupId,
            clientUserId = TestData.adminUser,
            enrolmentKey = regimeData.enrolment,
            agentCode = TestData.agentCode,
            count = 0
          )

          EmailStubs.verifyInvitationEmailInfoSent(testEmail(regimeData))
          DataStreamStub.verifyRespondToInvitationAuditSent(
            getRequestPath(invitation.invitationId),
            invitations.find(_.status == PartialAuth).get,
            accepted = true,
            isStride = false,
            Some(regimeData.partialAuthEnrolment)
          )
        }
      }
    }

  s"PUT /agent-client-relationships/authorisation-response/accept/:invitationId for IRV" should {
    "return 201 when client accepts invitation successfully" in {
      // Authorised as client
      IrvTestData.clientAuthStubs()

      // Create IRV relationship
      AfiRelationshipStub.givenCreateAfiRelationshipSucceeds(
        arn = TestData.arn,
        service = IrvTestData.service.id,
        clientId = IrvTestData.clientId.value
      )

      EnrolmentStoreProxyStubs.givenUpdateEnrolmentFriendlyNameResponse(
        TestData.groupId,
        IrvTestData.enrolment.tag,
        NO_CONTENT
      )
      AucdStubs.givenCacheRefresh(TestData.arn)
      EmailStubs.givenEmailSent(testEmail(IrvTestData))

      val invitation = pendingInvitation(IrvTestData)
      invitationRepo.collection.insertOne(invitation).toFuture().futureValue

      val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
      result.status shouldBe 204

      val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
      invitations.size shouldBe 1
      invitations.head.status shouldBe Accepted

      EmailStubs.verifyInvitationEmailInfoSent(testEmail(IrvTestData))
      DataStreamStub.verifyRespondToInvitationAuditSent(
        getRequestPath(invitation.invitationId),
        invitations.head,
        accepted = true,
        isStride = false,
        Some(IrvTestData.enrolment)
      )
    }

    "return 500 when AFI responds with an error" in {
      // Authorised as client
      IrvTestData.clientAuthStubs()

      // Create IRV relationship
      AfiRelationshipStub.givenCreateAfiRelationshipFails(
        arn = TestData.arn,
        service = IrvTestData.service.id,
        clientId = IrvTestData.clientId.value
      )

      val invitation = pendingInvitation(IrvTestData)
      invitationRepo.collection.insertOne(invitation).toFuture().futureValue

      val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
      result.status shouldBe 500

      val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
      invitations.size shouldBe 1
      invitations.head.status shouldBe Pending

      DataStreamStub.verifyAuditRequestNotSent(AgentClientRelationshipEvent.RespondToInvitation)
    }
  }

  s"PUT /agent-client-relationships/authorisation-response/accept/:invitationId for a client with an existing ETMP relationship for this agent" should {
    "recover from a failed authorisation by reauthorising the agent in ETMP" in {
      // Authorised as client
      CgtTestData.clientAuthStubs()

      // Fetch agent details
      RelationshipStubs.givenPrincipalAgentUser(TestData.arn, TestData.groupId)
      UsersGroupsSearchStubs.givenGroupInfo(TestData.groupId, TestData.agentCode)
      UsersGroupsSearchStubs.givenAdminUser(TestData.groupId, TestData.adminUser)

      // No existing EACD relationship for this client
      RelationshipStubs.givenDelegatedGroupIdsNotExistFor(CgtTestData.enrolment)

      // Create ETMP relationship fails with 422 (Incorrect Relationship Authorisation Profile)
      stubFor(post(urlEqualTo(s"/etmp/RESTAdapter/rosm/agent-relationship"))
        .withRequestBody(containing("0001"))
        .willReturn(
          aResponse()
            .withStatus(422)
            .withBody(s"""{"reason": "Incorrect Relationship Authorisation Profile"}""")
        )
        .inScenario("retry") // Having to use scenario to simulate a retry because WireMock does not support multiple responses for the same request
        .whenScenarioStateIs(Scenario.STARTED)
        .willSetStateTo("failed"))
      // Deauthorise existing ETMP relationship
      HipStub.givenAgentCanBeDeallocated(CgtTestData.clientId, TestData.arn)
      // Create ETMP relationship succeeds on retry
      stubFor(post(urlEqualTo(s"/etmp/RESTAdapter/rosm/agent-relationship"))
        .withRequestBody(containing("0001"))
        .willReturn(
          aResponse()
            .withStatus(200)
            .withBody(s"""{"processingDate": "2001-12-17T09:30:47Z"}""")
        )
        .inScenario("retry")
        .whenScenarioStateIs("failed"))

      // Create EACD relationship
      EnrolmentStoreProxyStubs.givenEnrolmentAllocationSucceeds(
        groupId = TestData.groupId,
        clientUserId = TestData.adminUser,
        enrolmentKey = CgtTestData.enrolment,
        agentCode = TestData.agentCode
      )

      EnrolmentStoreProxyStubs.givenUpdateEnrolmentFriendlyNameResponse(
        TestData.groupId,
        CgtTestData.enrolment.tag,
        NO_CONTENT
      )
      AucdStubs.givenCacheRefresh(TestData.arn)
      EmailStubs.givenEmailSent(testEmail(CgtTestData))

      val invitation = pendingInvitation(CgtTestData)
      invitationRepo.collection.insertOne(invitation).toFuture().futureValue

      val result = doAgentPutRequest(getRequestPath(invitation.invitationId))
      result.status shouldBe 204

      val invitations: Seq[Invitation] = invitationRepo.findAllForAgent(TestData.arn.value).futureValue
      invitations.size shouldBe 1
      invitations.head.status shouldBe Accepted

      // ETMP relationship created twice (first failed, second succeeded)
      HipStub.verifyAgentCanBeAllocatedCalled(
        CgtTestData.clientId,
        TestData.arn,
        count = 2
      )

      // EACD relationship created
      EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
        groupId = TestData.groupId,
        clientUserId = TestData.adminUser,
        enrolmentKey = CgtTestData.enrolment,
        agentCode = TestData.agentCode
      )

      EmailStubs.verifyInvitationEmailInfoSent(testEmail(CgtTestData))
      DataStreamStub.verifyRespondToInvitationAuditSent(
        getRequestPath(invitation.invitationId),
        invitations.head,
        accepted = true,
        isStride = false,
        Some(CgtTestData.enrolment)
      )
    }
  }

}

class VatSupportingInvitationRecoveryISpec
extends BaseISpec
with HipStub {

  override def additionalConfig: Map[String, Any] = Map("features.vat-supporting-enrolment-enabled" -> true)

  "VAT invitation acceptance" should {
    "use the same lock for either role for an agent and VRN" in {
      val invitationRepo = app.injector.instanceOf[InvitationsRepository]
      val arn = TestData.arn
      val vrn = Vrn("101747641")
      val invitations = Seq(Vat, VatSupp).map { (service: Service) =>
        Invitation.createNew(
          arn.value,
          service,
          vrn,
          "Test Client",
          "Test Agent",
          "agent@example.com",
          LocalDate.now(),
          Some("business")
        )
      }
      invitationRepo.collection.insertMany(invitations).toFuture().futureValue
      val now = Instant.now()
      mongoLockRepository.collection
        .insertOne(Lock(
          s"vat-role-${arn.value}-${vrn.value}",
          "in-flight-acceptance",
          now,
          now.plusSeconds(30)
        ))
        .toFuture()
        .futureValue

      invitations.foreach { invitation =>
        val path = s"/agent-client-relationships/authorisation-response/accept/${invitation.invitationId}"
        AuthStub.givenAuthorisedAsVatClient(FakeRequest("PUT", path), vrn)
        doAgentPutRequest(path).status shouldBe 423
        invitationRepo.findOneById(invitation.invitationId).futureValue.get.status shouldBe Pending
      }
      HipStub.verifyAgentCanBeAllocatedCalled(
        vrn,
        arn,
        count = 0
      )
    }
  }

  "retrying a VAT role change after EACD removed the old role and HIP deletion failed" should {
    "resume HIP deletion before allocating the supporting role" in {
      val invitationRepo = app.injector.instanceOf[InvitationsRepository]
      val deleteRecordRepo = app.injector.instanceOf[DeleteRecordRepository]
      val arn = TestData.arn
      val vrn = Vrn("101747641")
      val mainEnrolment = EnrolmentKey(Vat, vrn)
      val supportingEnrolment = EnrolmentKey(VatSupp, vrn)
      val invitation = Invitation.createNew(
        arn.value,
        VatSupp,
        vrn,
        "Test Client",
        "Test Agent",
        "agent@example.com",
        LocalDate.now(),
        Some("business")
      )
      val path = s"/agent-client-relationships/authorisation-response/accept/${invitation.invitationId}"
      invitationRepo.collection.insertOne(invitation).toFuture().futureValue

      AuthStub.givenAuthorisedAsVatClient(FakeRequest("PUT", path), vrn)
      RelationshipStubs.givenPrincipalAgentUser(arn, TestData.groupId)
      RelationshipStubs.givenDelegatedGroupIdsExistFor(mainEnrolment, Set(TestData.groupId))
      RelationshipStubs.givenEnrolmentDeallocationSucceeds(TestData.groupId, mainEnrolment)
      AucdStubs.givenCacheRefresh(arn)
      stubFor(
        post(urlEqualTo("/etmp/RESTAdapter/rosm/agent-relationship"))
          .withRequestBody(containing("\"0002\""))
          .willReturn(aResponse().withStatus(500))
      )

      doAgentPutRequest(path).status shouldBe 502

      val failedDeletion = deleteRecordRepo.findBy(arn, mainEnrolment).futureValue.get
      failedDeletion.syncToESStatus shouldBe Some(SyncStatus.Success)
      failedDeletion.syncToETMPStatus shouldBe Some(SyncStatus.Failed)
      invitationRepo.findOneById(invitation.invitationId).futureValue.get.status shouldBe Pending
      HipStub.verifyAgentCanBeAllocatedCalled(
        vrn,
        arn,
        count = 0
      )

      RelationshipStubs.givenDelegatedGroupIdsNotExistFor(mainEnrolment)
      HipStub.givenAgentCanBeDeallocated(vrn, arn)
      HipStub.givenAgentCanBeAllocated(vrn, arn)
      UsersGroupsSearchStubs.givenGroupInfo(TestData.groupId, TestData.agentCode)
      UsersGroupsSearchStubs.givenAdminUser(TestData.groupId, TestData.adminUser)
      EnrolmentStoreProxyStubs.givenEnrolmentAllocationSucceeds(
        TestData.groupId,
        TestData.adminUser,
        supportingEnrolment,
        TestData.agentCode
      )
      EnrolmentStoreProxyStubs.givenUpdateEnrolmentFriendlyNameResponse(
        TestData.groupId,
        supportingEnrolment.tag,
        NO_CONTENT
      )

      doAgentPutRequest(path).status shouldBe NO_CONTENT

      HipStub.verifyAgentDeallocationCalled(
        vrn,
        arn,
        count = 2
      )
      HipStub.verifyAgentCanBeAllocatedCalled(vrn, arn)
      deleteRecordRepo.findBy(arn, mainEnrolment).futureValue shouldBe None
      invitationRepo.findOneById(invitation.invitationId).futureValue.get.status shouldBe Accepted
    }
  }

}
