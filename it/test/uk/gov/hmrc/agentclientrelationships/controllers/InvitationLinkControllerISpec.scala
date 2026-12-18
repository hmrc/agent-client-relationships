/*
 * Copyright 2024 HM Revenue & Customs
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

import play.api.http.Status.NOT_FOUND
import play.api.libs.json.Json
import play.api.test.FakeRequest
import play.api.test.Helpers.await
import play.api.test.Helpers.defaultAwaitTimeout
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.model.invitationLink.AgentReferenceRecord
import uk.gov.hmrc.agentclientrelationships.model.invitationLink.ExistingMainAgent
import uk.gov.hmrc.agentclientrelationships.model.invitationLink.ValidateInvitationResponse
import uk.gov.hmrc.agentclientrelationships.repository.AgentReferenceRepository
import uk.gov.hmrc.agentclientrelationships.repository.InvitationsRepository
import uk.gov.hmrc.agentclientrelationships.repository.PartialAuthRepository
import uk.gov.hmrc.agentclientrelationships.services.InvitationLinkService
import uk.gov.hmrc.agentclientrelationships.stubs.AuthStub
import uk.gov.hmrc.agentclientrelationships.stubs.HipStub
import uk.gov.hmrc.agentclientrelationships.support.TestData
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.Cbc
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.CbcNonUk
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.MtdIt
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.MtdItSupp
import uk.gov.hmrc.agentclientrelationships.testsupport.testdata.CbcNonUkTestData
import uk.gov.hmrc.auth.core.AuthConnector

import java.time.temporal.ChronoUnit
import java.time.Instant
import java.time.LocalDate
import scala.concurrent.ExecutionContext

class InvitationLinkControllerISpec
extends BaseISpec
with TestData
with HipStub {

  val uid = "TestUID"
  val existingAgentUid = "ExitingAgentUid"
  val normalizedAgentName = "TestNormalizedAgentName"
  val normalizedExistingAgentName = "ExistingAgent"
  val agentReferenceRecord: AgentReferenceRecord = AgentReferenceRecord(
    uid = uid,
    arn = arn,
    normalisedAgentNames = Seq(normalizedAgentName, "NormalisedAgentName2")
  )

  val existingAgentReferenceRecord: AgentReferenceRecord = AgentReferenceRecord(
    uid = existingAgentUid,
    arn = existingAgentArn,
    normalisedAgentNames = Seq(normalizedExistingAgentName)
  )

  val invitationsRepo: InvitationsRepository = app.injector.instanceOf[InvitationsRepository]
  val partialAuthRepo: PartialAuthRepository = app.injector.instanceOf[PartialAuthRepository]
  val agentReferenceRepo: AgentReferenceRepository = app.injector.instanceOf[AgentReferenceRepository]

  val agentReferenceService: InvitationLinkService = app.injector.instanceOf[InvitationLinkService]
  val authConnector: AuthConnector = app.injector.instanceOf[AuthConnector]
  given appConfig: AppConfig = app.injector.instanceOf[AppConfig]
  given ec: ExecutionContext = app.injector.instanceOf[ExecutionContext]

  val itsaServiceKeys = Json.arr(
    "HMRC-MTD-IT",
    "HMRC-PT",
    "HMRC-NI"
  )

  "validate invitation link" should {

    "return 200 status and valid JSON when agent reference and details are found and agent is not suspended " in {
      givenAuditConnector()

      givenAgentRecord(arn, agentRecordResponse)
      await(agentReferenceRepo.create(agentReferenceRecord))

      val result = doGetRequest(s"/agent-client-relationships/agent/agent-reference/uid/$uid/$normalizedAgentName")
      result.status shouldBe 200
      result.json shouldBe Json.obj("arn" -> arn.value, "name" -> agentRecord.agencyDetails.agencyName)
    }

    "return 404 status when agent reference is not found" in {
      givenAuditConnector()
      givenAgentRecord(arn, agentRecordResponse)

      val result = doGetRequest(s"/agent-client-relationships/agent/agent-reference/uid/$uid/$normalizedAgentName")
      result.status shouldBe 404
    }

    "return 404 status when normalisedAgentNames is not on agent reference list" in {
      givenAuditConnector()
      givenAgentRecord(arn, agentRecordResponse)
      await(agentReferenceRepo.create(agentReferenceRecord.copy(normalisedAgentNames = Seq("DummyNotMatching"))))

      val result = doGetRequest(s"/agent-client-relationships/agent/agent-reference/uid/$uid/$normalizedAgentName")
      result.status shouldBe 404
    }

    "return 404 status when agent name is missing" in {
      givenAuditConnector()
      givenAgentRecord(arn, agentRecordResponseWithNoAgentName)

      val result = doGetRequest(s"/agent-client-relationships/agent/agent-reference/uid/$uid/$normalizedAgentName")
      result.status shouldBe 404
    }

    "return 502 status agent details are not found" in {
      givenAuditConnector()
      givenAgentRecordErrorResponse(arn, 502)
      await(agentReferenceRepo.create(agentReferenceRecord))

      val result = doGetRequest(s"/agent-client-relationships/agent/agent-reference/uid/$uid/$normalizedAgentName")
      result.status shouldBe 502
    }

    "return 403 status when agent is suspended" in {
      givenAuditConnector()
      givenAgentRecord(arn, suspendedAgentRecordResponse)
      await(agentReferenceRepo.create(agentReferenceRecord))

      val result = doGetRequest(s"/agent-client-relationships/agent/agent-reference/uid/$uid/$normalizedAgentName")
      result.status shouldBe 403
    }
  }

  "create invitation link" should {

    "return 200 status and valid JSON when agent reference and details are found" in {
      val fakeRequest = FakeRequest("GET", s"/agent-client-relationships/agent/agent-link")
      givenAuditConnector()
      givenAuthorisedAsValidAgent(fakeRequest, arn.value)

      val normalisedName = agentRecord.agencyDetails.agencyName
        .toLowerCase()
        .replaceAll("\\s+", "-")
        .replaceAll("[^A-Za-z0-9-]", "")

      givenAgentRecord(arn, agentRecordResponse)
      await(agentReferenceRepo.create(agentReferenceRecord))

      val result = doGetRequest(s"/agent-client-relationships/agent/agent-link")
      result.status shouldBe 200
      result.json shouldBe Json.obj("uid" -> agentReferenceRecord.uid, "normalizedAgentName" -> normalisedName)
      agentReferenceRepo
        .findBy(agentReferenceRecord.uid)
        .futureValue
        .get
        .normalisedAgentNames should contain atLeastOneElementOf Seq(normalisedName)
    }

    "return 200 status and valid JSON when details are found and create new agent reference" in {
      val fakeRequest = FakeRequest("GET", s"/agent-client-relationships/agent/agent-link")
      givenAuditConnector()
      givenAuthorisedAsValidAgent(fakeRequest, arn.value)

      val normalisedName = agentRecord.agencyDetails.agencyName
        .toLowerCase()
        .replaceAll("\\s+", "-")
        .replaceAll("[^A-Za-z0-9-]", "")

      givenAgentRecord(arn, agentRecordResponse)

      val result = doGetRequest(s"/agent-client-relationships/agent/agent-link")
      result.status shouldBe 200

      agentReferenceRepo.findByArn(arn).futureValue.get.normalisedAgentNames should contain atLeastOneElementOf Seq(
        normalisedName
      )
    }
  }

  "validate invitation for client" should {

    val fakeRequest = FakeRequest("POST", s"/agent-client-relationships/client/validate-invitation")

    "return 200 status and appropriate JSON body when a matching agent and invitation is found" in {
      givenAuditConnector()
      givenUserIsSubscribedClient(nino)
      givenAgentRecord(arn, agentRecordResponse)
      givenDelegatedGroupIdsNotExistFor(mtdItEnrolmentKey)
      await(agentReferenceRepo.create(agentReferenceRecord))
      val pendingInvitation = await(
        invitationsRepo.create(
          arn.value,
          MtdIt,
          nino,
          "Erling Haal",
          "testAgentName",
          "agent@email.com",
          LocalDate.now(),
          Some("personal")
        )
      )

      val requestBody = Json.obj("uid" -> uid, "serviceKeys" -> itsaServiceKeys)
      val result = doAgentPostRequest(fakeRequest.uri, requestBody)
      val expectedResponse = ValidateInvitationResponse(
        pendingInvitation.invitationId,
        pendingInvitation.service,
        agentRecord.agencyDetails.agencyName,
        pendingInvitation.status,
        pendingInvitation.lastUpdated.truncatedTo(ChronoUnit.MILLIS),
        existingMainAgent = None,
        clientType = Some("personal")
      )

      result.status shouldBe 200
      result.json shouldBe Json.toJson(expectedResponse)
    }

    "return 200 status and appropriate JSON body when a matching agent and invitation plus existing main agent is found" in {
      givenAuditConnector()
      givenUserIsSubscribedClient(nino)
      givenAgentRecord(arn, agentRecordResponse)
      givenDelegatedGroupIdsExistFor(mtdItEnrolmentKey, Set(testExistingAgentGroup))
      givenGetAgentReferenceNumberFor(testExistingAgentGroup, existingAgentArn.value)
      givenAgentRecord(existingAgentArn, existingAgentRecordResponse)
      givenMtdItIdIsKnownFor(nino, mtdItId)
      await(agentReferenceRepo.create(agentReferenceRecord))
      val expectedExistingMainAgent = ExistingMainAgent(agencyName = "ExistingAgent", sameAgent = false)
      val pendingInvitation = await(
        invitationsRepo.create(
          arn.value,
          MtdIt,
          nino,
          "Erling Haal",
          "testAgentName",
          "agent@email.com",
          LocalDate.now(),
          Some("personal")
        )
      )

      val requestBody = Json.obj("uid" -> uid, "serviceKeys" -> itsaServiceKeys)
      val result = doAgentPostRequest(fakeRequest.uri, requestBody)
      val expectedResponse = ValidateInvitationResponse(
        pendingInvitation.invitationId,
        pendingInvitation.service,
        agentRecord.agencyDetails.agencyName,
        pendingInvitation.status,
        pendingInvitation.lastUpdated.truncatedTo(ChronoUnit.MILLIS),
        existingMainAgent = Some(expectedExistingMainAgent),
        clientType = Some("personal")
      )

      result.status shouldBe 200
      result.json shouldBe Json.toJson(expectedResponse)
    }

    "return 200 status and appropriate JSON body when a matching agent and invitation plus existing same main agent is found" in {
      givenAuditConnector()
      givenUserIsSubscribedClient(nino)
      givenAgentRecord(existingAgentArn, existingAgentRecordResponse)
      givenDelegatedGroupIdsExistFor(mtdItEnrolmentKey, Set(testExistingAgentGroup))
      givenGetAgentReferenceNumberFor(testExistingAgentGroup, existingAgentArn.value)
      givenAgentRecord(existingAgentArn, existingAgentRecordResponse)
      await(agentReferenceRepo.create(existingAgentReferenceRecord))
      givenMtdItIdIsKnownFor(nino, mtdItId)
      val expectedExistingMainAgent = ExistingMainAgent(agencyName = "ExistingAgent", sameAgent = true)
      val pendingInvitation = await(
        invitationsRepo.create(
          existingAgentArn.value,
          MtdItSupp,
          nino,
          "Erling Haal",
          "testAgentName",
          "agent@email.com",
          LocalDate.now(),
          Some("personal")
        )
      )

      val requestBody = Json.obj("uid" -> existingAgentUid, "serviceKeys" -> itsaServiceKeys)
      val result = doAgentPostRequest(fakeRequest.uri, requestBody)
      val expectedResponse = ValidateInvitationResponse(
        pendingInvitation.invitationId,
        pendingInvitation.service,
        existingAgentRecord.agencyDetails.agencyName,
        pendingInvitation.status,
        pendingInvitation.lastUpdated.truncatedTo(ChronoUnit.MILLIS),
        existingMainAgent = Some(expectedExistingMainAgent),
        clientType = Some("personal")
      )

      result.status shouldBe 200
      result.json shouldBe Json.toJson(expectedResponse)
    }

    "return 200 status and correct JSON when a matching agent, invitation and existing main agent with partial auth is found" in {
      givenAuditConnector()
      givenUserIsSubscribedClient(nino)
      await(
        partialAuthRepo.create(
          created = Instant.now(),
          existingAgentArn,
          "HMRC-MTD-IT",
          nino
        )
      )
      givenMtdItIdIsUnKnownFor(nino)
      givenAgentRecord(arn, agentRecordResponse)
      givenAgentRecord(existingAgentArn, existingAgentRecordResponse)
      await(agentReferenceRepo.create(agentReferenceRecord))
      val expectedExistingMainAgent = ExistingMainAgent(agencyName = "ExistingAgent", sameAgent = false)
      val pendingInvitation = await(
        invitationsRepo.create(
          arn.value,
          MtdIt,
          nino,
          "Erling Haal",
          "testAgentName",
          "agent@email.com",
          LocalDate.now(),
          Some("personal")
        )
      )

      val requestBody = Json.obj(
        "uid" -> uid,
        "serviceKeys" -> Json.arr(
          "HMRC-MTD-IT",
          "HMRC-NI",
          "HMRC-PT"
        )
      )
      val result = doAgentPostRequest(fakeRequest.uri, requestBody)
      val expectedResponse = ValidateInvitationResponse(
        pendingInvitation.invitationId,
        pendingInvitation.service,
        agentRecord.agencyDetails.agencyName,
        pendingInvitation.status,
        pendingInvitation.lastUpdated.truncatedTo(ChronoUnit.MILLIS),
        existingMainAgent = Some(expectedExistingMainAgent),
        clientType = Some("personal")
      )

      result.status shouldBe 200
      result.json shouldBe Json.toJson(expectedResponse)
    }

    "return 200 status and correct JSON when a matching agent, invitation and existing same main agent with partial auth is found" in {
      givenAuditConnector()
      givenUserIsSubscribedClient(nino)
      await(
        partialAuthRepo.create(
          created = Instant.now(),
          existingAgentArn,
          "HMRC-MTD-IT",
          nino
        )
      )
      givenMtdItIdIsUnKnownFor(nino)
      givenAgentRecord(existingAgentArn, existingAgentRecordResponse)
      await(agentReferenceRepo.create(existingAgentReferenceRecord))
      val expectedExistingMainAgent = ExistingMainAgent(agencyName = "ExistingAgent", sameAgent = true)
      val pendingInvitation = await(
        invitationsRepo.create(
          existingAgentArn.value,
          MtdItSupp,
          nino,
          "Erling Haal",
          "testAgentName",
          "agent@email.com",
          LocalDate.now(),
          Some("personal")
        )
      )

      val requestBody = Json.obj("uid" -> existingAgentUid, "serviceKeys" -> Json.arr("HMRC-MTD-IT", "HMRC-PT"))
      val result = doAgentPostRequest(fakeRequest.uri, requestBody)
      val expectedResponse = ValidateInvitationResponse(
        pendingInvitation.invitationId,
        pendingInvitation.service,
        existingAgentRecord.agencyDetails.agencyName,
        pendingInvitation.status,
        pendingInvitation.lastUpdated.truncatedTo(ChronoUnit.MILLIS),
        existingMainAgent = Some(expectedExistingMainAgent),
        clientType = Some("personal")
      )

      result.status shouldBe 200
      result.json shouldBe Json.toJson(expectedResponse)
    }

    "return 200 status and appropriate JSON body when a matching agent and invitation for ITSA supporting agent is found" in {
      givenAuditConnector()
      givenUserIsSubscribedClient(nino)
      givenAgentRecord(arn, agentRecordResponse)
      givenDelegatedGroupIdsNotExistFor(mtdItEnrolmentKey)
      await(agentReferenceRepo.create(agentReferenceRecord))
      val pendingInvitation = await(
        invitationsRepo.create(
          arn.value,
          MtdItSupp,
          nino,
          "Erling Haal",
          "testAgentName",
          "agent@email.com",
          LocalDate.now(),
          Some("personal")
        )
      )

      val requestBody = Json.obj("uid" -> uid, "serviceKeys" -> itsaServiceKeys)
      val result = doAgentPostRequest(fakeRequest.uri, requestBody)
      val expectedResponse = ValidateInvitationResponse(
        pendingInvitation.invitationId,
        pendingInvitation.service,
        agentRecord.agencyDetails.agencyName,
        pendingInvitation.status,
        pendingInvitation.lastUpdated.truncatedTo(ChronoUnit.MILLIS),
        existingMainAgent = None,
        clientType = Some("personal")
      )

      result.status shouldBe 200
      result.json shouldBe Json.toJson(expectedResponse)
    }

    "return 200 status and appropriate JSON body when a matching agent, invitation and existing agent for CBC UK is found" in {
      givenAuditConnector()
      givenAuthorisedAsCbcUkClient(
        fakeRequest,
        utr,
        cbcId
      )
      givenAgentRecord(arn, agentRecordResponse)
      givenDelegatedGroupIdsExistFor(cbcUkEnrolmentKey, Set(testExistingAgentGroup))
      givenGetAgentReferenceNumberFor(testExistingAgentGroup, existingAgentArn.value)
      givenAgentRecord(existingAgentArn, existingAgentRecordResponse)
      await(agentReferenceRepo.create(agentReferenceRecord))
      val pendingInvitation = await(
        invitationsRepo.create(
          arn.value,
          Cbc,
          cbcId,
          "Erling Haal",
          "testAgentName",
          "agent@email.com",
          LocalDate.now(),
          Some("personal")
        )
      )

      val requestBody = Json.obj("uid" -> uid, "serviceKeys" -> Json.arr("HMRC-CBC-ORG"))
      val result = doAgentPostRequest(fakeRequest.uri, requestBody)
      val expectedExistingMainAgent = ExistingMainAgent(agencyName = "ExistingAgent", sameAgent = false)
      val expectedResponse = ValidateInvitationResponse(
        pendingInvitation.invitationId,
        pendingInvitation.service,
        agentRecord.agencyDetails.agencyName,
        pendingInvitation.status,
        pendingInvitation.lastUpdated.truncatedTo(ChronoUnit.MILLIS),
        existingMainAgent = Some(expectedExistingMainAgent),
        clientType = Some("personal")
      )

      result.status shouldBe 200
      result.json shouldBe Json.toJson(expectedResponse)
    }

    "return 200 status and the corrected CBC Non-UK invitation when a CBC UK invitation exists but the client has a CBC Non-UK enrolment" in {
      givenAuditConnector()
      AuthStub.givenAuthorisedAsClientWithEnrolment(CbcNonUkTestData.enrolment, Seq("allEnrolments"))
      givenAgentRecord(arn, agentRecordResponse)
      givenDelegatedGroupIdsNotExistFor(CbcNonUkTestData.enrolment)
      await(agentReferenceRepo.create(agentReferenceRecord))
      val pendingInvitation = await(
        invitationsRepo.create(
          arn.value,
          Cbc,
          cbcId,
          "Erling Haal",
          "testAgentName",
          "agent@email.com",
          LocalDate.now(),
          Some("business")
        )
      )

      val requestBody = Json.obj("uid" -> uid, "serviceKeys" -> Json.arr(CbcNonUk.id, Cbc.id))
      val result = doAgentPostRequest(fakeRequest.uri, requestBody)
      val expectedResponse = ValidateInvitationResponse(
        pendingInvitation.invitationId,
        CbcNonUk.id,
        agentRecord.agencyDetails.agencyName,
        pendingInvitation.status,
        pendingInvitation.lastUpdated.truncatedTo(ChronoUnit.MILLIS),
        existingMainAgent = None,
        clientType = Some("business")
      )

      result.status shouldBe 200
      result.json shouldBe Json.toJson(expectedResponse)

      val storedInvitation = await(invitationsRepo.findOneById(pendingInvitation.invitationId)).get
      storedInvitation.service shouldBe CbcNonUk.id
      storedInvitation.suppliedClientId shouldBe cbcId.value
    }

    "return 400 status when invalid JSON is provided" in {
      givenAuditConnector()

      val requestBody = Json.obj("foo" -> "bar")
      val result = doAgentPostRequest(fakeRequest.uri, requestBody)

      result.status shouldBe 400
    }

    "return 403 status" when {

      "the agent is suspended" in {
        givenAuditConnector()
        givenUserIsSubscribedClient(nino)
        givenAgentRecord(arn, suspendedAgentRecordResponse)
        givenDelegatedGroupIdsNotExistFor(mtdItEnrolmentKey)
        await(agentReferenceRepo.create(agentReferenceRecord))
        await(
          invitationsRepo.create(
            arn.value,
            MtdIt,
            nino,
            "Erling Haal",
            "testAgentName",
            "agent@email.com",
            LocalDate.now(),
            Some("personal")
          )
        )

        val requestBody = Json.obj("uid" -> uid, "serviceKeys" -> itsaServiceKeys)
        val result = doAgentPostRequest(fakeRequest.uri, requestBody)

        result.status shouldBe 403
      }

      "the provided service key does not exist in the client's enrolments" in {
        givenAuditConnector()
        givenUserIsSubscribedClient(nino)
        givenAgentRecord(arn, agentRecordResponse)
        await(agentReferenceRepo.create(agentReferenceRecord))
        await(
          invitationsRepo.create(
            arn.value,
            MtdIt,
            nino,
            "Erling Haal",
            "testAgentName",
            "agent@email.com",
            LocalDate.now(),
            Some("personal")
          )
        )

        val requestBody = Json.obj("uid" -> uid, "serviceKeys" -> Json.arr("HMRC-MADE-UP"))
        val result = doAgentPostRequest(fakeRequest.uri, requestBody)

        result.status shouldBe 403
      }
    }

    "return 404 status" when {

      "no invitations were found in the invitations collection for the given agent" in {
        givenAuditConnector()
        givenUserIsSubscribedClient(nino)
        givenAgentRecord(arn, agentRecordResponse)
        await(agentReferenceRepo.create(agentReferenceRecord))

        val requestBody = Json.obj("uid" -> uid, "serviceKeys" -> itsaServiceKeys)
        val result = doAgentPostRequest(fakeRequest.uri, requestBody)

        result.status shouldBe 404
      }

      "the provided service key does not match with an existing invitation" in {
        givenAuditConnector()
        givenUserIsSubscribedClient(vrn)
        givenAgentRecord(arn, agentRecordResponse)
        await(agentReferenceRepo.create(agentReferenceRecord))
        await(
          invitationsRepo.create(
            arn.value,
            MtdIt,
            nino,
            "Erling Haal",
            "testAgentName",
            "agent@email.com",
            LocalDate.now(),
            Some("personal")
          )
        )

        val requestBody = Json.obj("uid" -> uid, "serviceKeys" -> Json.arr("HMRC-MTD-VAT"))
        val result = doAgentPostRequest(fakeRequest.uri, requestBody)

        result.status shouldBe 404
      }

      "the agent reference record could not be obtained for the given agent" in {
        givenAuditConnector()
        givenUserIsSubscribedClient(nino)
        givenAgentRecordErrorResponse(arn, NOT_FOUND)
        await(
          invitationsRepo.create(
            arn.value,
            MtdIt,
            nino,
            "Erling Haal",
            "testAgentName",
            "agent@email.com",
            LocalDate.now(),
            Some("personal")
          )
        )

        val requestBody = Json.obj("uid" -> uid, "serviceKeys" -> itsaServiceKeys)
        val result = doAgentPostRequest(fakeRequest.uri, requestBody)

        result.status shouldBe 404
      }
    }
  }

}
