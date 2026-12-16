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

import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.{eq => equ}
import org.mockito.Mockito.*
import org.scalatest.BeforeAndAfterEach
import org.scalatest.concurrent.ScalaFutures
import org.scalatest.freespec.AnyFreeSpecLike
import org.scalatest.matchers.should.Matchers
import uk.gov.hmrc.agentclientrelationships.connectors.*
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey
import uk.gov.hmrc.agentclientrelationships.model.UserId
import uk.gov.hmrc.agentclientrelationships.repository.PartialAuthRepository
import uk.gov.hmrc.agentclientrelationships.repository.{SyncStatus => _}
import uk.gov.hmrc.agentclientrelationships.support.ResettingMockitoSugar
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Arn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Enrolment
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Identifier
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Vrn
import uk.gov.hmrc.domain.*
import play.api.mvc.RequestHeader
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import play.api.test.FakeRequest

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class CheckRelationshipServiceSpec
extends AnyFreeSpecLike
with Matchers
with ScalaFutures
with BeforeAndAfterEach
with ResettingMockitoSugar {

  val arn: Arn = Arn("AARN0000002")
  private val taxIdentifier: TaxIdentifier = Vrn("101747641")
  private val enrolment: Enrolment = Enrolment(
    "HMRC-MTD-VAT",
    "activated",
    "Edward Stone",
    Seq(Identifier("VRN", taxIdentifier.value))
  )
  private val enrolmentKeyStr: String = "HMRC-MTD-VAT~VRN~101747641"
  private val enrolmentKey: EnrolmentKey = EnrolmentKey(enrolmentKeyStr)
  val userId = UserId("testUserId")
  val groupId = "testGroupId"
  val agentCode: AgentCode = AgentCode("ABC1234")

  private val mockPartialAuthRepo = mock[PartialAuthRepository]
  private val mockAgentRecordService = mock[AgentRecordService]
  private val mockHipConnector = mock[HipConnector]
  private val mockAgentFiConnector = mock[AgentFiRelationshipConnector]

  given request: RequestHeader = FakeRequest()

  "checkForRelationship (user level)" - {
    "when relationship exists between client and agent" - {
      "should return 200 (even if the client is not assigned to the user in EACD) when the client is unallocated (not in any access groups)" in {
        val es = mock[EnrolmentStoreProxyConnector]
        when(es.getDelegatedGroupIdsFor(equ(enrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(Set(groupId))
        )
        when(es.getEnrolmentsAssignedToUser(any[String], any[Option[String]])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq.empty)
        )
        when(es.getPrincipalGroupIdFor(equ(arn))(using any[RequestHeader])).thenReturn(Future.successful(groupId))
        val ap = resettingMock[AgentPermissionsConnector]
        when(ap.isClientUnassigned(equ(arn), equ(enrolmentKey))(using any[RequestHeader])).thenReturn(Future.successful(true))
        val gs = mock[UsersGroupsSearchConnector]
        when(gs.getGroupUsers(any[String])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq(UserDetails(userId = Some(userId.value))))
        )

        val crs =
          new CheckRelationshipsService(
            es,
            ap,
            mockAgentRecordService,
            mockHipConnector,
            gs,
            mockPartialAuthRepo,
            mockAgentFiConnector,
            mock[AppConfig]
          )
        crs
          .checkForRelationship(
            arn,
            Some(userId),
            enrolmentKey
          )
          .futureValue shouldBe true
      }
      "should return 404 if the client is in at least an access groups but the user has not been assigned the client" in {
        val es = mock[EnrolmentStoreProxyConnector]
        when(es.getDelegatedGroupIdsFor(equ(enrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(Set(groupId))
        )
        when(es.getEnrolmentsAssignedToUser(any[String], any[Option[String]])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq.empty)
        )
        when(es.getPrincipalGroupIdFor(equ(arn))(using any[RequestHeader])).thenReturn(Future.successful(groupId))
        val ap = resettingMock[AgentPermissionsConnector]
        when(ap.isClientUnassigned(equ(arn), equ(enrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(false)
        )
        val gs = mock[UsersGroupsSearchConnector]
        when(gs.getGroupUsers(any[String])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq(UserDetails(userId = Some(userId.value))))
        )

        val crs =
          new CheckRelationshipsService(
            es,
            ap,
            mockAgentRecordService,
            mockHipConnector,
            gs,
            mockPartialAuthRepo,
            mockAgentFiConnector,
            mock[AppConfig]
          )
        crs
          .checkForRelationship(
            arn,
            Some(userId),
            enrolmentKey
          )
          .futureValue shouldBe false
      }
      "should return 200 if the client is in at least an access groups and the user has been assigned the client" in {
        val es = mock[EnrolmentStoreProxyConnector]
        when(es.getDelegatedGroupIdsFor(equ(enrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(Set(groupId))
        )
        when(es.getEnrolmentsAssignedToUser(any[String], any[Option[String]])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq(enrolment))
        )
        when(es.getPrincipalGroupIdFor(equ(arn))(using any[RequestHeader])).thenReturn(Future.successful(groupId))
        val ap = resettingMock[AgentPermissionsConnector]
        when(ap.isClientUnassigned(equ(arn), equ(enrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(false)
        )
        val gs = mock[UsersGroupsSearchConnector]
        when(gs.getGroupUsers(any[String])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq(UserDetails(userId = Some(userId.value))))
        )

        val crs =
          new CheckRelationshipsService(
            es,
            ap,
            mockAgentRecordService,
            mockHipConnector,
            gs,
            mockPartialAuthRepo,
            mockAgentFiConnector,
            mock[AppConfig]
          )
        crs
          .checkForRelationship(
            arn,
            Some(userId),
            enrolmentKey
          )
          .futureValue shouldBe true
      }
      "should return 200 for an assigned UK CBC client with multiple identifiers" in {
        val cbcEnrolmentKey = EnrolmentKey("HMRC-CBC-ORG~cbcId~XACBC1234567890~UTR~1234567890")
        val cbcEnrolment = Enrolment(
          "HMRC-CBC-ORG",
          "activated",
          "CBC client",
          Seq(
            Identifier("UTR", "1234567890"),
            Identifier("cbcId", "XACBC1234567890")
          )
        )
        val es = mock[EnrolmentStoreProxyConnector]
        when(es.getDelegatedGroupIdsFor(equ(cbcEnrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(Set(groupId))
        )
        when(es.getEnrolmentsAssignedToUser(any[String], any[Option[String]])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq(cbcEnrolment))
        )
        when(es.getPrincipalGroupIdFor(equ(arn))(using any[RequestHeader])).thenReturn(Future.successful(groupId))
        val ap = resettingMock[AgentPermissionsConnector]
        when(ap.isClientUnassigned(equ(arn), equ(cbcEnrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(false)
        )
        val gs = mock[UsersGroupsSearchConnector]
        when(gs.getGroupUsers(any[String])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq(UserDetails(userId = Some(userId.value))))
        )

        val crs =
          new CheckRelationshipsService(
            es,
            ap,
            mockAgentRecordService,
            mockHipConnector,
            gs,
            mockPartialAuthRepo,
            mockAgentFiConnector,
            mock[AppConfig]
          )
        crs
          .checkForRelationship(
            arn,
            Some(userId),
            cbcEnrolmentKey
          )
          .futureValue shouldBe true
      }
    }
    "when relationship does not exist between client and agent" - {
      "should return 404" in {
        val es = mock[EnrolmentStoreProxyConnector]
        when(es.getDelegatedGroupIdsFor(equ(enrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(Set.empty[String])
        )
        when(es.getPrincipalGroupIdFor(equ(arn))(using any[RequestHeader])).thenReturn(Future.successful(groupId))
        val ap = mock[AgentPermissionsConnector]
        val gs = mock[UsersGroupsSearchConnector]
        when(gs.getGroupUsers(any[String])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq(UserDetails(userId = Some(userId.value))))
        )

        val relationshipsService =
          new CheckRelationshipsService(
            es,
            ap,
            mockAgentRecordService,
            mockHipConnector,
            gs,
            mockPartialAuthRepo,
            mockAgentFiConnector,
            mock[AppConfig]
          )
        relationshipsService
          .checkForRelationship(
            arn,
            Some(userId),
            enrolmentKey
          )
          .futureValue shouldBe false
      }
    }
    "when user does not belong to the agent's group" - {
      "should return 404" in {
        val es = mock[EnrolmentStoreProxyConnector]
        when(es.getDelegatedGroupIdsFor(equ(enrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(Set(groupId))
        )
        when(es.getEnrolmentsAssignedToUser(any[String], any[Option[String]])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq.empty)
        )
        when(es.getPrincipalGroupIdFor(equ(arn))(using any[RequestHeader])).thenReturn(Future.successful(groupId))
        val ap = resettingMock[AgentPermissionsConnector]
        when(ap.isClientUnassigned(equ(arn), equ(enrolmentKey))(using any[RequestHeader])).thenReturn(Future.successful(true))
        val gs = mock[UsersGroupsSearchConnector]
        when(gs.getGroupUsers(any[String])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq(UserDetails(userId = Some("someOtherUserId"))))
        )

        val crs =
          new CheckRelationshipsService(
            es,
            ap,
            mockAgentRecordService,
            mockHipConnector,
            gs,
            mockPartialAuthRepo,
            mockAgentFiConnector,
            mock[AppConfig]
          )
        crs
          .checkForRelationship(
            arn,
            Some(userId),
            enrolmentKey
          )
          .futureValue shouldBe false
      }
    }
  }

  "checkForRelationship (agency level)" - {
    "when relationship exists between client and agent" - {
      "should return 200" in {
        val es = mock[EnrolmentStoreProxyConnector]
        when(es.getDelegatedGroupIdsFor(equ(enrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(Set(groupId))
        )
        when(es.getPrincipalGroupIdFor(equ(arn))(using any[RequestHeader])).thenReturn(Future.successful(groupId))
        val ap = resettingMock[AgentPermissionsConnector]
        val gs = mock[UsersGroupsSearchConnector]
        when(gs.getGroupUsers(any[String])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq(UserDetails(userId = Some(userId.value))))
        )

        val crs =
          new CheckRelationshipsService(
            es,
            ap,
            mockAgentRecordService,
            mockHipConnector,
            gs,
            mockPartialAuthRepo,
            mockAgentFiConnector,
            mock[AppConfig]
          )
        crs
          .checkForRelationship(
            arn,
            None,
            enrolmentKey
          )
          .futureValue shouldBe true
      }
    }
    "when relationship does not exist between client and agent" - {
      "should return 404" in {
        val es = mock[EnrolmentStoreProxyConnector]
        when(es.getDelegatedGroupIdsFor(equ(enrolmentKey))(using any[RequestHeader])).thenReturn(
          Future.successful(Set.empty[String])
        )
        when(es.getPrincipalGroupIdFor(equ(arn))(using any[RequestHeader])).thenReturn(Future.successful(groupId))
        val ap = mock[AgentPermissionsConnector]
        val gs = mock[UsersGroupsSearchConnector]
        when(gs.getGroupUsers(any[String])(using any[RequestHeader])).thenReturn(
          Future.successful(Seq(UserDetails(userId = Some(userId.value))))
        )

        val relationshipsService =
          new CheckRelationshipsService(
            es,
            ap,
            mockAgentRecordService,
            mockHipConnector,
            gs,
            mockPartialAuthRepo,
            mockAgentFiConnector,
            mock[AppConfig]
          )
        relationshipsService
          .checkForRelationship(
            arn,
            None,
            enrolmentKey
          )
          .futureValue shouldBe false
      }
    }
  }

}
