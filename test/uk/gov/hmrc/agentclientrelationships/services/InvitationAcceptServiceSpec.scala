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
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.{eq => eqs}
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.verifyNoInteractions
import org.mockito.Mockito.when
import play.api.mvc.AnyContentAsEmpty
import play.api.mvc.RequestHeader
import play.api.test.FakeRequest
import play.api.test.Helpers.await
import play.api.test.Helpers.defaultAwaitTimeout
import uk.gov.hmrc.agentclientrelationships.audit.AuditData
import uk.gov.hmrc.agentclientrelationships.auth.CurrentUser
import uk.gov.hmrc.agentclientrelationships.mocks.*
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.model.*
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.MtdIt
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.MtdItSupp
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.PersonalIncomeRecord
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.Vat
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.VatSupp
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Arn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.MtdItId
import uk.gov.hmrc.agentclientrelationships.model.identifiers.NinoWithoutSuffix
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Vrn
import uk.gov.hmrc.agentclientrelationships.repository.InvitationsRepository.endedByClient
import uk.gov.hmrc.agentclientrelationships.support.ResettingMockitoSugar
import uk.gov.hmrc.agentclientrelationships.support.UnitSpec
import uk.gov.hmrc.auth.core.retrieve.Credentials

import java.time.Instant
import java.time.LocalDate
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

class InvitationAcceptServiceSpec
extends UnitSpec
with ResettingMockitoSugar
with MockCreateRelationshipsService
with MockItsaDeauthAndCleanupService
with MockEmailService
with MockInvitationsRepository
with MockPartialAuthRepository
with MockAgentFiRelationshipConnector
with MockAuditService {

  def also: AfterWord = afterWord("also")

  private val appConfig = mock[AppConfig]
  when(appConfig.mainEnrolments).thenReturn(Map(MtdItSupp.id -> MtdIt.id, VatSupp.id -> Vat.id))

  object TestService
  extends InvitationAcceptService(
    createRelationshipsService = mockCreateRelationshipsService,
    emailService = mockEmailService,
    itsaDeauthAndCleanupService = mockItsaDeauthAndCleanupService,
    invitationsRepository = mockInvitationsRepository,
    partialAuthRepository = mockPartialAuthRepository,
    agentFiRelationshipConnector = mockAgentFiRelationshipConnector,
    auditService = mockAuditService,
    appConfig = appConfig,
    lockService = new FakeLockService
  )

  given ec: ExecutionContext = ExecutionContext.Implicits.global
  given request: FakeRequest[AnyContentAsEmpty.type] = FakeRequest()
  given auditData: AuditData = new AuditData
  given currentUser: CurrentUser = CurrentUser(
    credentials = Some(Credentials("GG-00001", "GovernmentGateway")),
    affinityGroup = None
  )

  val testArn: Arn = Arn("ARN1234567890")
  val testArn2: Arn = Arn("ARN1234567899")
  val testArn3: Arn = Arn("ARN1234567895")
  val testName = "testClientName"
  val testAgentName = "testAgentName"
  val testAgentEmail = "agent@email.com"
  val testOldInvitationId = "testOldInvitationId"
  val testVrn: Vrn = Vrn("1234567890")
  val testNino: NinoWithoutSuffix = NinoWithoutSuffix("AB123456")
  val testMtdItId: MtdItId = MtdItId("XAIT0000111122")

  val vatEnrolment: EnrolmentKey = EnrolmentKey(Vat, testVrn)
  val vatInvitation: Invitation = Invitation.createNew(
    testArn.value,
    Vat,
    testVrn,
    testName,
    testAgentName,
    testAgentEmail,
    LocalDate.now(),
    Some("business")
  )
  val oltVatInvitation: Invitation = Invitation
    .createNew(
      testArn2.value,
      Vat,
      testVrn,
      testName,
      testAgentName,
      testAgentEmail,
      LocalDate.now(),
      Some("business")
    )
    .copy(status = Accepted)

  val pirEnrolment: EnrolmentKey = EnrolmentKey(PersonalIncomeRecord, testNino)
  val pirInvitation: Invitation = Invitation.createNew(
    testArn.value,
    PersonalIncomeRecord,
    testNino,
    testName,
    testAgentName,
    testAgentEmail,
    LocalDate.now(),
    Some("personal")
  )
  val oldPirInvitation: Invitation = Invitation
    .createNew(
      testArn2.value,
      PersonalIncomeRecord,
      testNino,
      testName,
      testAgentName,
      testAgentEmail,
      LocalDate.now(),
      Some("personal")
    )
    .copy(status = Accepted)

  val itsaEnrolment: EnrolmentKey = EnrolmentKey(MtdIt, testMtdItId)
  val itsaInvitation: Invitation = Invitation.createNew(
    testArn.value,
    MtdIt,
    testNino,
    testName,
    testAgentName,
    testAgentEmail,
    LocalDate.now(),
    Some("personal")
  )
  val altItsaEnrolment: EnrolmentKey = EnrolmentKey(MtdIt, testNino)
  val altItsaInvitation: Invitation = Invitation.createNew(
    testArn.value,
    MtdIt,
    testNino,
    testName,
    testAgentName,
    testAgentEmail,
    LocalDate.now(),
    Some("personal")
  )
  val oldItsaInvitation: Invitation = Invitation
    .createNew(
      testArn2.value,
      MtdIt,
      testNino,
      testName,
      testAgentName,
      testAgentEmail,
      LocalDate.now(),
      Some("personal")
    )
    .copy(status = Accepted)
  val oldAltItsaInvitation: Invitation = Invitation
    .createNew(
      testArn3.value,
      MtdIt,
      testNino,
      testName,
      testAgentName,
      testAgentEmail,
      LocalDate.now(),
      Some("personal")
    )
    .copy(status = PartialAuth)
  val oldAltItsaPartialAuth: PartialAuthRelationship = PartialAuthRelationship(
    Instant.now(),
    testArn3.value,
    MtdIt.id,
    testNino.nino,
    active = true,
    Instant.now()
  )
  val itsaSuppEnrolment: EnrolmentKey = EnrolmentKey(MtdItSupp, testMtdItId)
  val itsaSuppInvitation: Invitation = Invitation.createNew(
    testArn.value,
    MtdItSupp,
    testNino,
    testName,
    testAgentName,
    testAgentEmail,
    LocalDate.now(),
    Some("personal")
  )
  val altItsaSuppEnrolment: EnrolmentKey = EnrolmentKey(MtdItSupp, testNino)
  val altItsaSuppInvitation: Invitation = Invitation.createNew(
    testArn.value,
    MtdItSupp,
    testNino,
    testName,
    testAgentName,
    testAgentEmail,
    LocalDate.now(),
    Some("personal")
  )

  "accept" when {
    // GENERIC CASES
    s"called with a general case invitation" should {
      "create a relationship" should
        also {
          "update the invitation's status, deauth previously accepted invitations and send a confirmation email" in {
            when(mockItsaDeauthAndCleanupService.deleteFullRelationship(
              eqs(testArn),
              eqs(EnrolmentKey(VatSupp, testVrn)),
              eqs(testVrn)
            )(using any[RequestHeader], any[CurrentUser])).thenReturn(Future.successful(Some(false)))
            mockDeauthAcceptedInvitations(
              VatSupp.id,
              Some(testArn.value),
              testVrn.value,
              None,
              endedByClient
            )(
              Future.successful(false)
            )
            mockCreateRelationship(testArn, vatEnrolment)(Future.successful(Some(Done)))
            mockUpdateStatus(vatInvitation.invitationId, Accepted)(
              Future.successful(vatInvitation.copy(status = Accepted))
            )
            mockDeauthAcceptedInvitations(
              vatEnrolment.service,
              None,
              vatInvitation.suppliedClientId,
              Some(vatInvitation.invitationId),
              endedByClient
            )(
              Future.successful(true)
            )
            mockSendAcceptedEmail(vatInvitation)()

            TestService.acceptInvitation(vatInvitation, vatEnrolment).futureValue shouldBe vatInvitation.copy(status = Accepted)

            // Verifying non blocking side effects actually happen
            verifySideEffectsOccur { _ =>
              verify(mockInvitationsRepository, times(2)).deauthAcceptedInvitations(
                any[String],
                any[Option[String]],
                any[String],
                any[Option[String]],
                any[String],
                any[Instant]
              )
              verify(mockEmailService, times(1)).sendAcceptedEmail(any[Invitation], any[Boolean])(using any[RequestHeader])
            }
          }
        }
    }
    "called with a VAT supporting invitation" should {
      "leave the invitation pending when the existing main relationship is locked" in {
        val invitation = Invitation.createNew(
          testArn.value,
          VatSupp,
          testVrn,
          testName,
          testAgentName,
          testAgentEmail,
          LocalDate.now(),
          Some("business")
        )
        when(mockItsaDeauthAndCleanupService.deleteFullRelationship(
          eqs(testArn),
          eqs(vatEnrolment),
          eqs(testVrn)
        )(using any[RequestHeader], any[CurrentUser])).thenReturn(Future.successful(None))

        TestService.acceptInvitation(invitation, EnrolmentKey(VatSupp, testVrn)).failed.futureValue shouldBe CreateRelationshipLocked

        verifyNoInteractions(
          mockCreateRelationshipsService,
          mockInvitationsRepository,
          mockEmailService
        )
      }

      "clean up the same agent's main authorisation and leave other supporting agents alone" in {
        val invitation = Invitation.createNew(
          testArn.value,
          VatSupp,
          testVrn,
          testName,
          testAgentName,
          testAgentEmail,
          LocalDate.now(),
          Some("business")
        )
        val enrolment = EnrolmentKey(VatSupp, testVrn)
        when(mockItsaDeauthAndCleanupService.deleteFullRelationship(
          eqs(testArn),
          eqs(vatEnrolment),
          eqs(testVrn)
        )(using any[RequestHeader], any[CurrentUser])).thenReturn(Future.successful(Some(true)))
        mockDeauthAcceptedInvitations(
          Vat.id,
          Some(testArn.value),
          testVrn.value,
          None,
          endedByClient
        )(
          Future.successful(true)
        )
        mockCreateRelationship(testArn, enrolment)(Future.successful(Some(Done)))
        mockUpdateStatus(invitation.invitationId, Accepted)(Future.successful(invitation.copy(status = Accepted)))
        mockSendAcceptedEmail(invitation)()

        TestService.acceptInvitation(invitation, enrolment).futureValue shouldBe invitation.copy(status = Accepted)

        verify(mockInvitationsRepository).deauthAcceptedInvitations(
          eqs(Vat.id),
          eqs(Some(testArn.value)),
          eqs(testVrn.value),
          eqs(None),
          eqs(endedByClient),
          any[Instant]
        )
        verify(mockInvitationsRepository, times(1)).deauthAcceptedInvitations(
          any[String],
          any[Option[String]],
          any[String],
          any[Option[String]],
          any[String],
          any[Instant]
        )
      }
    }
    // PERSONAL-INCOME-RECORD
    "called with a PERSONAL-INCOME-RECORD invitation" should {
      "create a relationship via agent fi relationship" should
        also {
          "update the invitation's status, deauth previously accepted invitations and send a confirmation email" in {
            mockCreateFiRelationship(
              testArn,
              pirInvitation.service,
              pirInvitation.suppliedClientId
            )
            mockUpdateStatus(pirInvitation.invitationId, Accepted)(
              Future.successful(pirInvitation.copy(status = Accepted))
            )
            mockDeauthAcceptedInvitations(
              pirEnrolment.service,
              None,
              pirInvitation.suppliedClientId,
              Some(pirInvitation.invitationId),
              endedByClient
            )(
              Future.successful(true)
            )
            mockSendAcceptedEmail(pirInvitation)()

            await(TestService.acceptInvitation(pirInvitation, pirEnrolment)) shouldBe pirInvitation.copy(status = Accepted)

            // Verifying non blocking side effects actually happen
            verifySideEffectsOccur { _ =>
              verify(mockInvitationsRepository, times(1)).deauthAcceptedInvitations(
                any[String],
                any[Option[String]],
                any[String],
                any[Option[String]],
                any[String],
                any[Instant]
              )
              verify(mockEmailService, times(1)).sendAcceptedEmail(any[Invitation], any[Boolean])(using any[RequestHeader])
            }
          }
        }
    }
    // ITSA
    "called with a HMRC-MTD-IT invitation" should {
      "check for and deauth an existing itsa relationship with the same agent" should
        also {
          "check for and deauth an existing partial auth and create a relationship" should
            also {
              "update the invitation's status, deauth previously accepted invitations and send a confirmation email" in {
                mockDeleteSameAgentRelationship(
                  MtdIt.id,
                  testArn.value,
                  Some(testMtdItId.value),
                  testNino.nino
                )(Future.successful(true))
                mockFindMainAgent(testNino.nino)(Future.successful(Some(oldAltItsaPartialAuth)))
                mockDeauthorisePartialAuth(
                  MtdIt.id,
                  testNino,
                  testArn3
                )(Future.successful(true))
                mockCreateRelationship(testArn, itsaEnrolment)(Future.successful(Some(Done)))
                mockUpdateStatus(itsaInvitation.invitationId, Accepted)(
                  Future.successful(itsaInvitation.copy(status = Accepted))
                )
                mockDeauthAcceptedInvitations(
                  itsaEnrolment.service,
                  None,
                  itsaInvitation.suppliedClientId,
                  Some(itsaInvitation.invitationId),
                  endedByClient
                )(
                  Future.successful(true)
                )
                mockSendAcceptedEmail(itsaInvitation)()

                await(TestService.acceptInvitation(itsaInvitation, itsaEnrolment)) shouldBe itsaInvitation.copy(status = Accepted)

                // Verifying non blocking side effects actually happen
                verifySideEffectsOccur { _ =>
                  verify(mockInvitationsRepository, times(1)).deauthAcceptedInvitations(
                    any[String],
                    any[Option[String]],
                    any[String],
                    any[Option[String]],
                    any[String],
                    any[Instant]
                  )
                  verify(mockEmailService, times(1)).sendAcceptedEmail(any[Invitation], any[Boolean])(using any[RequestHeader])
                }
              }
            }
        }
    }
    // ITSA-SUPP
    "called with a HMRC-MTD-IT-SUPP invitation" should {
      "check for and deauth an existing itsa relationship with the same agent" should
        also {
          "create a relationship" should
            also {
              "update the invitation's status and send a confirmation email" in {
                mockDeleteSameAgentRelationship(
                  MtdItSupp.id,
                  testArn.value,
                  Some(testMtdItId.value),
                  testNino.nino
                )(Future.successful(true))
                mockCreateRelationship(testArn, itsaSuppEnrolment)(Future.successful(Some(Done)))
                mockUpdateStatus(itsaSuppInvitation.invitationId, Accepted)(
                  Future.successful(itsaSuppInvitation.copy(status = Accepted))
                )
                mockSendAcceptedEmail(itsaSuppInvitation)()

                await(TestService.acceptInvitation(itsaSuppInvitation, itsaSuppEnrolment)) shouldBe
                  itsaSuppInvitation.copy(status = Accepted)

                // Verifying non blocking side effects actually happen
                verifySideEffectsOccur { _ =>
                  verify(mockEmailService, times(1)).sendAcceptedEmail(any[Invitation], any[Boolean])(using any[RequestHeader])
                }
              }
            }
        }
    }
    // ALT ITSA
    "called with a HMRC-MTD-IT alt itsa invitation" should {
      "check for and deauth an existing itsa relationship with the same agent" should
        also {
          "check for and deauth an existing partial auth then create a new one" should
            also {
              "update the invitation's status, check for and deauth previously accepted invitations and send a confirmation email" in {
                mockDeleteSameAgentRelationship(
                  MtdIt.id,
                  testArn.value,
                  None,
                  testNino.nino
                )(Future.successful(true))
                mockFindMainAgent(testNino.nino)(Future.successful(Some(oldAltItsaPartialAuth)))
                mockDeauthorisePartialAuth(
                  MtdIt.id,
                  testNino,
                  testArn3
                )(Future.successful(true))
                mockCreatePartialAuth(
                  testArn,
                  MtdIt.id,
                  testNino
                )()
                mockUpdateStatus(altItsaInvitation.invitationId, PartialAuth)(
                  Future.successful(altItsaInvitation.copy(status = PartialAuth))
                )
                mockDeauthAcceptedInvitations(
                  altItsaInvitation.service,
                  None,
                  altItsaInvitation.suppliedClientId,
                  Some(altItsaInvitation.invitationId),
                  endedByClient
                )(
                  Future.successful(true)
                )
                mockSendAcceptedEmail(altItsaInvitation, isAltItsa = true)()

                await(TestService.acceptInvitation(altItsaInvitation, altItsaEnrolment)) shouldBe
                  altItsaInvitation.copy(status = PartialAuth)

                // Verifying non blocking side effects actually happen
                verifySideEffectsOccur { _ =>
                  verify(mockInvitationsRepository, times(1)).deauthAcceptedInvitations(
                    any[String],
                    any[Option[String]],
                    any[String],
                    any[Option[String]],
                    any[String],
                    any[Instant]
                  )
                  verify(mockEmailService, times(1)).sendAcceptedEmail(any[Invitation], any[Boolean])(using any[RequestHeader])
                }
              }
            }
        }
    }
    // ALT ITSA SUPP
    "called with a HMRC-MTD-IT-SUPP alt itsa invitation" should {
      "check for and deauth an existing itsa relationship with the same agent" should
        also {
          "create a new partial auth" should
            also {
              "update the invitation's status and send a confirmation email" in {
                mockDeleteSameAgentRelationship(
                  MtdItSupp.id,
                  testArn.value,
                  None,
                  testNino.nino
                )(Future.successful(true))
                mockCreatePartialAuth(
                  testArn,
                  MtdItSupp.id,
                  testNino
                )()
                mockUpdateStatus(altItsaSuppInvitation.invitationId, PartialAuth)(
                  Future.successful(altItsaSuppInvitation.copy(status = PartialAuth))
                )
                mockSendAcceptedEmail(altItsaSuppInvitation)()

                await(TestService.acceptInvitation(altItsaSuppInvitation, altItsaSuppEnrolment)) shouldBe
                  altItsaSuppInvitation.copy(status = PartialAuth)

                // Verifying non blocking side effects actually happen
                verifySideEffectsOccur { _ =>
                  verify(mockEmailService, times(1)).sendAcceptedEmail(any[Invitation], any[Boolean])(using any[RequestHeader])
                }
              }
            }
        }
    }
  }

}
