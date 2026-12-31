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
import com.github.tomakehurst.wiremock.client.WireMock.delete
import com.github.tomakehurst.wiremock.client.WireMock.equalToJson
import com.github.tomakehurst.wiremock.client.WireMock.getAllServeEvents
import com.github.tomakehurst.wiremock.client.WireMock.post
import com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor
import com.github.tomakehurst.wiremock.client.WireMock.stubFor
import com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo
import com.github.tomakehurst.wiremock.client.WireMock.verify
import com.github.tomakehurst.wiremock.stubbing.Scenario
import com.github.tomakehurst.wiremock.stubbing.ServeEvent
import play.api.i18n.Lang
import play.api.i18n.Langs
import play.api.i18n.MessagesApi
import play.api.libs.json.Json
import play.api.test.Helpers.NO_CONTENT
import uk.gov.hmrc.agentclientrelationships.audit.AgentClientRelationshipEvent
import uk.gov.hmrc.agentclientrelationships.audit.AuditData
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
import uk.gov.hmrc.agentclientrelationships.services.DeleteRelationshipsService
import uk.gov.hmrc.agentclientrelationships.stubs.AfiRelationshipStub
import uk.gov.hmrc.agentclientrelationships.stubs.AucdStubs
import uk.gov.hmrc.agentclientrelationships.stubs.AuthStub
import uk.gov.hmrc.agentclientrelationships.stubs.DataStreamStub
import uk.gov.hmrc.agentclientrelationships.stubs.EmailStubs
import uk.gov.hmrc.agentclientrelationships.stubs.EnrolmentStoreProxyStubs
import uk.gov.hmrc.agentclientrelationships.stubs.HipStub
import uk.gov.hmrc.agentclientrelationships.stubs.RelationshipStubs
import uk.gov.hmrc.agentclientrelationships.stubs.UsersGroupsSearchStubs
import uk.gov.hmrc.agentclientrelationships.support.NoRequest
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.CgtTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.IrvTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.ItsaSuppTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.ItsaTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.TaxRegimeTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.TestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.VatSuppTestData
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.VatTestData

import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import scala.concurrent.ExecutionContext
import scala.jdk.CollectionConverters.*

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

  "Accepting a VAT supporting invitation for the same agent after a failed main-role deletion" should {
    "keep the invitation pending until HIP deletion recovers" in {
      val arn = TestData.arn
      val groupId = TestData.groupId
      val oldEnrolment = VatTestData.enrolment
      val newEnrolment = VatSuppTestData.enrolment
      val invitation = pendingInvitation(VatSuppTestData)
      val acceptPath = getRequestPath(invitation.invitationId)
      val hipUrl = "/etmp/RESTAdapter/rosm/agent-relationship"
      val hipPath = urlEqualTo(hipUrl)
      val eacdDeleteUrl = s"/tax-enrolments/groups/$groupId/enrolments/${oldEnrolment.tag}"
      val deletionScenario = "VAT main role deletion"

      def vatPayload(
        action: String,
        profile: String,
        exclusive: Boolean
      ) = Json.obj(
        "arn" -> arn.value,
        "refNumber" -> VatTestData.clientId.value,
        "regime" -> "VATC",
        "idType" -> "VRN",
        "relationshipType" -> "ZA01",
        "action" -> action,
        "authProfile" -> profile,
        "isExclusiveAgent" -> exclusive
      )

      val mainDelete = vatPayload(
        "0002",
        "ALL00001",
        true
      )
      val supportingCreate = vatPayload(
        "0001",
        "VATCS001",
        false
      )
      val supportingDelete = vatPayload(
        "0002",
        "VATCS001",
        false
      )

      def hipWrites =
        getAllServeEvents().asScala.reverseIterator
          .filter(event => event.getRequest.getUrl == hipUrl && event.getRequest.getMethod.getName == "POST")
          .toList

      def retryResult(event: ServeEvent) =
        (
          Json.parse(event.getRequest.getBodyAsString),
          event.getResponseDefinition.getStatus,
          (Json.parse(event.getResponseDefinition.getBody) \ "code").as[String]
        )

      val hipSuccess = aResponse().withStatus(200).withBody("""{"processingDate":"2001-12-17T09:30:47Z"}""")

      AucdStubs.givenCacheRefresh(arn)
      VatSuppTestData.clientAuthStubs()
      RelationshipStubs.givenPrincipalAgentUser(arn, groupId)
      UsersGroupsSearchStubs.givenGroupInfo(groupId, TestData.agentCode)
      UsersGroupsSearchStubs.givenAdminUser(groupId, TestData.adminUser)
      RelationshipStubs.givenDelegatedGroupIdsExistFor(oldEnrolment, Set(groupId))
      stubFor(delete(urlEqualTo(eacdDeleteUrl))
        .inScenario(deletionScenario)
        .whenScenarioStateIs(Scenario.STARTED)
        .willSetStateTo("EACD deallocated")
        .willReturn(aResponse().withStatus(NO_CONTENT)))
      stubFor(post(hipPath).withRequestBody(equalToJson(mainDelete.toString))
        .inScenario(deletionScenario)
        .whenScenarioStateIs("EACD deallocated")
        .willReturn(aResponse().withStatus(500)))
      invitationRepo.collection.insertOne(invitation).toFuture().futureValue

      doAgentPutRequest(acceptPath).status shouldBe 502

      EnrolmentStoreProxyStubs.verifyEnrolmentDeallocationAttempt(groupId, oldEnrolment)
      hipWrites.map(event => (Json.parse(event.getRequest.getBodyAsString), event.getResponseDefinition.getStatus)) shouldBe
        List((mainDelete, 500))
      val deletionRecord = deleteRecordRepository.findBy(arn, oldEnrolment).futureValue.get
      deletionRecord.needToDeleteEtmpRecord shouldBe true
      deletionRecord.needToDeleteEsRecord shouldBe false

      RelationshipStubs.givenDelegatedGroupIdsNotExistFor(oldEnrolment)
      stubFor(post(hipPath).withRequestBody(equalToJson(supportingCreate.toString)).willReturn(
        aResponse().withStatus(422)
          .withBody("""{"code":"004","text":"Incorrect Relationship Authorisation Profile"}""")
      ))
      // ACR tries to remove the requested profile before retrying its creation.
      stubFor(post(hipPath).withRequestBody(equalToJson(supportingDelete.toString)).willReturn(
        aResponse().withStatus(422).withBody("""{"code":"014","text":"No active relationship found"}""")
      ))

      val writesBeforeRetry = hipWrites.size
      doAgentPutRequest(acceptPath).status shouldBe 500

      hipWrites.drop(writesBeforeRetry).map(retryResult) shouldBe List(
        (supportingCreate, 422, "004"),
        (supportingDelete, 422, "014"),
        (supportingCreate, 422, "004")
      )
      verify(0, postRequestedFor(urlPathEqualTo(s"/tax-enrolments/groups/$groupId/enrolments/${newEnrolment.tag}")))
      invitationRepo.findAllForAgent(arn.value).futureValue.map(_.status) shouldBe Seq(Pending)
      deleteRecordRepository.findBy(arn, oldEnrolment).futureValue.map(_.copy(headerCarrier = None)) shouldBe
        Some(deletionRecord.copy(headerCarrier = None))

      stubFor(post(hipPath).withRequestBody(equalToJson(mainDelete.toString)).willReturn(hipSuccess))
      val deleteService = app.injector.instanceOf[DeleteRelationshipsService]
      deleteService.checkDeleteRecordAndEventuallyResume(arn, oldEnrolment)(using NoRequest, new AuditData).futureValue shouldBe true

      hipWrites.drop(writesBeforeRetry + 3).map(event => Json.parse(event.getRequest.getBodyAsString)) shouldBe List(mainDelete)
      EnrolmentStoreProxyStubs.verifyEnrolmentDeallocationAttempt(groupId, oldEnrolment)
      deleteRecordRepository.findBy(arn, oldEnrolment).futureValue shouldBe None

      stubFor(post(hipPath).withRequestBody(equalToJson(supportingCreate.toString)).willReturn(hipSuccess))
      EnrolmentStoreProxyStubs.givenEnrolmentAllocationSucceeds(
        groupId,
        TestData.adminUser,
        newEnrolment,
        TestData.agentCode
      )
      EnrolmentStoreProxyStubs.givenUpdateEnrolmentFriendlyNameResponse(
        groupId,
        newEnrolment.tag,
        NO_CONTENT
      )
      EmailStubs.givenEmailSent(testEmail(VatSuppTestData))

      doAgentPutRequest(acceptPath).status shouldBe NO_CONTENT

      hipWrites.drop(writesBeforeRetry + 4).map(event => Json.parse(event.getRequest.getBodyAsString)) shouldBe List(supportingCreate)
      EnrolmentStoreProxyStubs.verifyEnrolmentAllocationAttempt(
        groupId,
        TestData.adminUser,
        newEnrolment,
        TestData.agentCode
      )
      invitationRepo.findAllForAgent(arn.value).futureValue.map(_.status) shouldBe Seq(Accepted)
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
