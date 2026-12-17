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
import org.mockito.ArgumentMatchers.eq as eqTo
import org.mockito.Mockito.when
import org.scalatest.prop.TableDrivenPropertyChecks.*
import org.scalatest.prop.Tables.Table
import org.scalatestplus.mockito.MockitoSugar.mock
import play.api.mvc.RequestHeader
import play.api.test.FakeRequest
import play.api.test.Helpers.await
import play.api.test.Helpers.defaultAwaitTimeout
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.connectors.ClientDetailsConnector
import uk.gov.hmrc.agentclientrelationships.connectors.EnrolmentStoreProxyConnector
import uk.gov.hmrc.agentclientrelationships.connectors.HipConnector
import uk.gov.hmrc.agentclientrelationships.model.CitizenDetails
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.ClientStatus.Deregistered
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.ClientStatus.Inactive
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.ClientStatus.Insolvent
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.KnownFactType.*
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.*
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.cbc.SimpleCbcSubscription
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.cgt.CgtSubscriptionDetails
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.cgt.CgtTypeOfPerson
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.itsa.ItsaDesignatoryDetails
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.pillar2.Pillar2Record
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.ppt.PptSubscriptionDetails
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.vat.VatCustomerDetails
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.vat.VatIndividual
import uk.gov.hmrc.agentclientrelationships.model.identifiers.MtdItId
import uk.gov.hmrc.agentclientrelationships.model.identifiers.NinoWithoutSuffix
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Urn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Utr
import uk.gov.hmrc.agentclientrelationships.support.UnitSpec
import uk.gov.hmrc.domain.TaxIdentifier

import java.time.LocalDate
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class ClientDetailsServiceSpec
extends UnitSpec {

  val mockClientDetailsConnector: ClientDetailsConnector = mock[ClientDetailsConnector]
  val mockEsConnector: EnrolmentStoreProxyConnector = mock[EnrolmentStoreProxyConnector]
  val mockHipConnector: HipConnector = mock[HipConnector]
  val mockValidationService: ValidationService = mock[ValidationService]
  val mockAppConfig: AppConfig = mock[AppConfig]
  when(mockAppConfig.supportingToMainMap).thenReturn(Map("HMRC-MTD-IT-SUPP" -> "HMRC-MTD-IT"))
  val service =
    new ClientDetailsService(
      mockClientDetailsConnector,
      mockEsConnector,
      mockHipConnector,
      mockValidationService,
      mockAppConfig
    )
  given request: RequestHeader = FakeRequest()
  val nino: NinoWithoutSuffix = NinoWithoutSuffix("AA000001")

  ".findClientDetails" when {

    "the service is HMRC-MTD-IT" when {

      "the ITSA Citizen Details API returns a Not Found (404) response" should {

        "return a ClientDetailsNotFound error" in {
          when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )

          when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                ItsaDesignatoryDetails(
                  postCode = Some("AA1 1AA"),
                  country = Some("GREAT BRITAIN")
                )
              )
            )
          )

          await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Left(ClientDetailsNotFound)
        }

      }

      "the ITSA Designatory Details API returns a Not Found (404) response" should {

        "return a ClientDetailsNotFound error" in {
          when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                CitizenDetails(
                  Some("John"),
                  Some("Rocks"),
                  None,
                  Some("11223344")
                )
              )
            )
          )

          when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )

          await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Left(ClientDetailsNotFound)
        }

      }

      "the ITSA Citizen Details API and ITSA Designatory Details API both return an OK (200) response" when {

        "all the expected details are returned for a UK client" should {

          "return a ClientDetailsResponse" in {
            when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  CitizenDetails(
                    Some("John"),
                    Some("Rocks"),
                    None,
                    Some("11223344")
                  )
                )
              )
            )

            when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  ItsaDesignatoryDetails(
                    Some("AA1 1AA"),
                    Some("GREAT BRITAIN")
                  )
                )
              )
            )

            val resultModel = ClientDetailsResponse(
              "John Rocks",
              None,
              isOverseas = Some(false),
              Seq("AA11AA"),
              Some(PostalCode)
            )

            await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Right(resultModel)
          }

        }

        "all the expected details are returned for an overseas client" should {

          "return a ClientDetailsResponse with the mapped country code" in {
            when(mockAppConfig.overseasItsaEnabled).thenReturn(true)
            when(mockHipConnector.getMtdIdFor(eqTo(nino))(using any[RequestHeader])).thenReturn(Future.successful(Some(MtdItId("XAIT00000000001"))))

            when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  CitizenDetails(
                    Some("John"),
                    Some("Rocks"),
                    None,
                    Some("11223344")
                  )
                )
              )
            )

            when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  ItsaDesignatoryDetails(
                    Some("AA1 1AA"),
                    Some("ARMENIA")
                  )
                )
              )
            )

            val resultModel = ClientDetailsResponse(
              "John Rocks",
              None,
              isOverseas = Some(true),
              Seq("AM"),
              Some(CountryCode)
            )

            await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Right(resultModel)
          }

          "return supplied country when a country cannot be mapped" in {
            when(mockAppConfig.overseasItsaEnabled).thenReturn(true)
            when(mockHipConnector.getMtdIdFor(eqTo(nino))(using any[RequestHeader])).thenReturn(Future.successful(Some(MtdItId("XAIT00000000001"))))

            when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  CitizenDetails(
                    Some("John"),
                    Some("Rocks"),
                    None,
                    Some("11223344")
                  )
                )
              )
            )

            when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  ItsaDesignatoryDetails(
                    None,
                    Some("INVALID COUNTRY")
                  )
                )
              )
            )

            val resultModel = ClientDetailsResponse(
              "John Rocks",
              None,
              isOverseas = Some(true),
              Seq("INVALID COUNTRY"),
              Some(CountryCode)
            )

            await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Right(resultModel)
          }

          "return all relevant country codes when a historical country maps to multiple codes" in {
            when(mockAppConfig.overseasItsaEnabled).thenReturn(true)
            when(mockHipConnector.getMtdIdFor(eqTo(nino))(using any[RequestHeader])).thenReturn(Future.successful(Some(MtdItId("XAIT00000000001"))))

            when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  CitizenDetails(
                    Some("John"),
                    Some("Rocks"),
                    None,
                    Some("11223344")
                  )
                )
              )
            )

            when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  ItsaDesignatoryDetails(
                    None,
                    Some("ANTILLES (NETHERLANDS)")
                  )
                )
              )
            )

            val resultModel = ClientDetailsResponse(
              "John Rocks",
              None,
              isOverseas = Some(true),
              Seq(
                "AN",
                "CW",
                "SX",
                "BQ",
                "AW"
              ),
              Some(CountryCode)
            )

            await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Right(resultModel)
          }

          "return ClientDetailsNotFound when no MTD ID is found for overseas flow" in {
            when(mockAppConfig.overseasItsaEnabled).thenReturn(true)
            when(mockAppConfig.overseasItsaBlockPartialAuth).thenReturn(true)
            when(mockHipConnector.getMtdIdFor(eqTo(nino))(using any[RequestHeader])).thenReturn(Future.successful(None))

            when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  CitizenDetails(
                    Some("John"),
                    Some("Rocks"),
                    None,
                    Some("11223344")
                  )
                )
              )
            )

            when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  ItsaDesignatoryDetails(
                    None,
                    Some("ARMENIA")
                  )
                )
              )
            )

            await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Left(ClientDetailsNotFound)
          }

        }

        "the client name is empty/missing" should {
          val emptyNameCases = Table(
            ("scenario", "citizenDetails"),
            (
              "full name empty",
              CitizenDetails(
                Some(""),
                Some(""),
                None,
                Some("11223344")
              )
            ),
            (
              "full name missing",
              CitizenDetails(
                None,
                None,
                None,
                Some("11223344")
              )
            )
          )

          "return a ErrorRetrievingClientDetails error with the empty/missing name message" in {
            forAll(emptyNameCases) {
              (
                scenario,
                citizenDetails
              ) =>
                withClue(s"scenario: $scenario") {
                  when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
                    Future.successful(Right(citizenDetails))
                  )

                  when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
                    Future.successful(
                      Right(
                        ItsaDesignatoryDetails(
                          Some("AA1 1AA"),
                          Some("GREAT BRITAIN")
                        )
                      )
                    )
                  )

                  await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Left(ErrorRetrievingClientDetails(
                    200,
                    "Missing required data from ITSA APIs: Name"
                  ))
                }
            }
          }
        }

        "the post code is empty/missing for UK clients" should {
          val emptyPostCodeCases = Table(
            ("scenario", "designatoryDetails"),
            ("post code missing", ItsaDesignatoryDetails(None, Some("GREAT BRITAIN"))),
            ("post code empty", ItsaDesignatoryDetails(Some(""), Some("GREAT BRITAIN")))
          )

          "return a ErrorRetrievingClientDetails error with the empty/missing post code message" in {
            forAll(emptyPostCodeCases) {
              (
                scenario,
                designatoryDetails
              ) =>
                withClue(s"scenario: $scenario") {
                  when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
                    Future.successful(
                      Right(
                        CitizenDetails(
                          Some("John"),
                          Some("Rocks"),
                          None,
                          Some("11223344")
                        )
                      )
                    )
                  )

                  when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
                    Future.successful(Right(designatoryDetails))
                  )

                  await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Left(ErrorRetrievingClientDetails(
                    200,
                    "Missing required data from ITSA APIs: Post Code (UK Only)"
                  ))
                }
            }
          }

        }

        "the client Self Assessment Unique Taxpayer Reference number (SA UTR) is not returned" should {

          "return a ClientDetailsNotFound error" in {
            when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  CitizenDetails(
                    Some("John"),
                    Some("Rocks"),
                    None,
                    None
                  )
                )
              )
            )

            when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  ItsaDesignatoryDetails(
                    None,
                    Some("GREAT BRITAIN")
                  )
                )
              )
            )

            await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Left(ClientDetailsNotFound)
          }

        }

        "the country is missing" should {

          "return a ErrorRetrievingClientDetails error with the empty/missing country message" in {
            when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  CitizenDetails(
                    Some("John"),
                    Some("Rocks"),
                    None,
                    Some("11223344")
                  )
                )
              )
            )

            when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  ItsaDesignatoryDetails(
                    Some("AA1 1AA"),
                    None
                  )
                )
              )
            )

            await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Left(ErrorRetrievingClientDetails(
              200,
              "Missing required data from ITSA APIs: Country"
            ))
          }

        }

        "the name and post code are missing" should {

          "return a ErrorRetrievingClientDetails error with the empty/missing country message" in {
            when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  CitizenDetails(
                    Some(""),
                    Some(""),
                    None,
                    Some("11223344")
                  )
                )
              )
            )

            when(mockClientDetailsConnector.getItsaDesignatoryDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
              Future.successful(
                Right(
                  ItsaDesignatoryDetails(
                    None,
                    Some("GREAT BRITAIN")
                  )
                )
              )
            )

            await(service.findClientDetails("HMRC-MTD-IT", "AA000001B")) shouldBe Left(ErrorRetrievingClientDetails(
              200,
              "Missing required data from ITSA APIs: Name, Post Code (UK Only)"
            ))
          }

        }

      }
    }

    "the service is HMRC-MTD-VAT-SUPP" when {
      "the supporting enrolment is enabled" should {
        val enabledConfig = mock[AppConfig]
        when(enabledConfig.supportingToMainMap).thenReturn(Map("HMRC-MTD-VAT-SUPP" -> "HMRC-MTD-VAT"))
        val enabledService =
          new ClientDetailsService(
            mockClientDetailsConnector,
            mockEsConnector,
            mockHipConnector,
            mockValidationService,
            enabledConfig
          )

        "use VAT customer details for the VRN" in {
          when(mockClientDetailsConnector.getVatCustomerInfo(eqTo[String]("123456789"))(using any[RequestHeader])).thenReturn(
            Future.successful(Right(VatCustomerDetails(
              None,
              None,
              Some("VAT client"),
              Some(LocalDate.parse("2020-01-01")),
              false
            )))
          )

          await(enabledService.findClientDetails("HMRC-MTD-VAT-SUPP", "123456789")) shouldBe
            Right(ClientDetailsResponse(
              "VAT client",
              None,
              None,
              Seq("2020-01-01"),
              Some(Date)
            ))
        }
        "look up the friendly name on the supporting enrolment when VAT details are missing" in {
          val enrolment = EnrolmentKey("HMRC-MTD-VAT-SUPP~VRN~123456789")
          when(mockClientDetailsConnector.getVatCustomerInfo(eqTo("123456789"))(using any[RequestHeader]))
            .thenReturn(Future.successful(Left(ClientDetailsNotFound)))
          when(mockValidationService.validateForEnrolmentKey(
            eqTo("HMRC-MTD-VAT-SUPP"),
            eqTo("123456789"),
            eqTo(Option.empty[String])
          )(using any[RequestHeader])).thenReturn(Future.successful(enrolment))
          when(mockEsConnector.getDelegatedGroupIdsFor(eqTo(enrolment))(using any[RequestHeader]))
            .thenReturn(Future.successful(Set("supporting-group")))
          when(mockEsConnector.getFriendlyNameFor(eqTo(enrolment), eqTo("supporting-group"))(using any[RequestHeader]))
            .thenReturn(Future.successful(Some("Supporting friendly name")))

          await(enabledService.findClientDetails(
            "HMRC-MTD-VAT-SUPP",
            "123456789",
            ignoreMissingClientDetails = true
          )) shouldBe
            Right(ClientDetailsResponse(
              "Supporting friendly name",
              None,
              None,
              Seq.empty,
              None
            ))
        }
      }

      "the supporting enrolment is disabled" should {
        "return client details not found" in {
          await(service.findClientDetails("HMRC-MTD-VAT-SUPP", "123456789")) shouldBe Left(ClientDetailsNotFound)
          await(service.findClientDetails(
            "HMRC-MTD-VAT-SUPP",
            "123456789",
            ignoreMissingClientDetails = true
          )) shouldBe
            Left(ClientDetailsNotFound)
        }
      }
    }

    "the service is HMRC-MTD-VAT" when {

      "the VAT customer info API returns a successful response" should {

        val responseModel = VatCustomerDetails(
          Some("CFG"),
          Some(
            VatIndividual(
              Some("Mr"),
              Some("Ilkay"),
              Some("Silky"),
              Some("Gundo")
            )
          ),
          Some("CFG Solutions"),
          Some(LocalDate.parse("2020-01-01")),
          isInsolvent = true
        )

        "return a ClientDetailsResponse if expected data is returned" in {
          when(mockClientDetailsConnector.getVatCustomerInfo(eqTo[String]("123456789"))(using any[RequestHeader])).thenReturn(
            Future.successful(Right(responseModel))
          )

          val resultModel = ClientDetailsResponse(
            "CFG Solutions",
            Some(Insolvent),
            isOverseas = None,
            Seq("2020-01-01"),
            Some(Date)
          )

          await(service.findClientDetails("HMRC-MTD-VAT", "123456789")) shouldBe Right(resultModel)
        }

        // APB-12466 Agreed to ignore the date the client enters if we do not have a date to compare it with
        "return a ClientDetailsResponse when ETMP does not return an effectiveRegistrationDate" in {
          when(mockClientDetailsConnector.getVatCustomerInfo(eqTo[String]("123456789"))(using any[RequestHeader])).thenReturn(
            Future.successful(Right(responseModel.copy(effectiveRegistrationDate = None)))
          )

          val resultModel = ClientDetailsResponse(
            "CFG Solutions",
            Some(Insolvent),
            isOverseas = None,
            Seq.empty,
            None
          )

          await(service.findClientDetails("HMRC-MTD-VAT", "123456789")) shouldBe Right(resultModel)
        }

        "return a ClientDetailsNotFound error if no names are returned" in {
          val noNameModel = responseModel.copy(
            organisationName = None,
            tradingName = None,
            individual = None
          )

          when(mockClientDetailsConnector.getVatCustomerInfo(eqTo[String]("123456789"))(using any[RequestHeader])).thenReturn(
            Future.successful(Right(noNameModel))
          )

          await(service.findClientDetails("HMRC-MTD-VAT", "123456789")) shouldBe Left(ClientDetailsNotFound)
        }

      }

      "the VAT customer info API returns an unsuccessful response" should {

        "return the same error given by the connector" in {
          when(mockClientDetailsConnector.getVatCustomerInfo(eqTo[String]("123456789"))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )

          await(service.findClientDetails("HMRC-MTD-VAT", "123456789")) shouldBe Left(ClientDetailsNotFound)
        }

        "return empty client details when the ignore flag is true and a friendly name doesn't exist" in {
          when(mockClientDetailsConnector.getVatCustomerInfo(eqTo[String]("123456789"))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )
          when(
            mockValidationService.validateForEnrolmentKey(
              eqTo("HMRC-MTD-VAT"),
              eqTo("123456789"),
              eqTo(Option.empty[String])
            )(using any[RequestHeader])
          ).thenReturn(Future.successful(EnrolmentKey("HMRC-MTD-VAT~VRN~123456789")))
          when(
            mockEsConnector.getDelegatedGroupIdsFor(any[uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey])(using any[RequestHeader])
          ).thenReturn(Future.successful(Set.empty[String]))

          await(service.findClientDetails(
            "HMRC-MTD-VAT",
            "123456789",
            true
          )) shouldBe Right(
            ClientDetailsResponse(
              name = "",
              status = None,
              isOverseas = None,
              knownFacts = Seq.empty,
              knownFactType = None
            )
          )
        }

        "return the friendly name as the client name when the ignore flag is true and a friendly name exists" in {
          when(mockClientDetailsConnector.getVatCustomerInfo(eqTo[String]("123456789"))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )
          when(
            mockValidationService.validateForEnrolmentKey(
              eqTo("HMRC-MTD-VAT"),
              eqTo("123456789"),
              eqTo(Option.empty[String])
            )(using any[RequestHeader])
          ).thenReturn(Future.successful(EnrolmentKey("HMRC-MTD-VAT~VRN~123456789")))
          when(
            mockEsConnector.getDelegatedGroupIdsFor(any[uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey])(using any[RequestHeader])
          ).thenReturn(Future.successful(Set("group1")))
          when(mockEsConnector.getFriendlyNameFor(eqTo(EnrolmentKey("HMRC-MTD-VAT~VRN~123456789")), eqTo[String]("group1"))(using any[RequestHeader]))
            .thenReturn(Future.successful(Some("Friendly Name")))

          await(service.findClientDetails(
            "HMRC-MTD-VAT",
            "123456789",
            true
          )) shouldBe Right(
            ClientDetailsResponse(
              name = "Friendly Name",
              status = None,
              isOverseas = None,
              knownFacts = Seq.empty,
              knownFactType = None
            )
          )
        }
      }
    }

    "the service is HMRC-TERS-ORG" when {

      "the trust details API returns a successful response" should {

        "return a ClientDetailsResponse if expected data is returned" in {
          when(mockClientDetailsConnector.getTrustName(eqTo[String]("1234567890"))(using any[RequestHeader])).thenReturn(
            Future.successful(Right("The Safety Trust"))
          )

          val resultModel = ClientDetailsResponse(
            "The Safety Trust",
            None,
            isOverseas = None,
            Seq(),
            None
          )

          await(service.findClientDetails("HMRC-TERS-ORG", "1234567890")) shouldBe Right(resultModel)
        }
      }

      "the trust details API returns an unsuccessful response" should {

        "return the same error given by the connector" in {
          when(mockClientDetailsConnector.getTrustName(eqTo[String]("1234567890"))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )

          await(service.findClientDetails("HMRC-TERS-ORG", "1234567890")) shouldBe Left(ClientDetailsNotFound)
        }
      }
    }

    "the service is HMRC-TERSNT-ORG" when {

      "the trust details API returns a successful response" should {

        "return a ClientDetailsResponse if expected data is returned" in {
          when(mockClientDetailsConnector.getTrustName(eqTo[String]("XXTRUST12345678"))(using any[RequestHeader])).thenReturn(
            Future.successful(Right("The Safety Trust"))
          )

          val resultModel = ClientDetailsResponse(
            "The Safety Trust",
            None,
            isOverseas = None,
            Seq(),
            None
          )

          await(service.findClientDetails("HMRC-TERSNT-ORG", "XXTRUST12345678")) shouldBe Right(resultModel)
        }
      }

      "the trust details API returns an unsuccessful response" should {

        "return the same error given by the connector" in {
          when(mockClientDetailsConnector.getTrustName(eqTo[String]("XXTRUST12345678"))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )

          await(service.findClientDetails("HMRC-TERSNT-ORG", "XXTRUST12345678")) shouldBe Left(ClientDetailsNotFound)
        }
      }
    }

    "the service is IR-SA" when {

      "the Citizen Details API returns a successful response" should {

        "return a ClientDetailsResponse if expected data is returned" in {
          when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                CitizenDetails(
                  Some("John"),
                  Some("Rocks"),
                  Some(LocalDate.parse("2000-01-01")),
                  None
                )
              )
            )
          )

          val resultModel = ClientDetailsResponse(
            "John Rocks",
            None,
            isOverseas = None,
            Seq("2000-01-01"),
            Some(Date)
          )

          await(service.findClientDetails("PERSONAL-INCOME-RECORD", "AA000001B")) shouldBe Right(resultModel)
        }

        "return a ClientDetailsNotFound error if no date of birth was returned" in {
          when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                CitizenDetails(
                  Some("John"),
                  Some("Rocks"),
                  None,
                  None
                )
              )
            )
          )

          await(service.findClientDetails("PERSONAL-INCOME-RECORD", "AA000001B")) shouldBe Left(ClientDetailsNotFound)
        }

        "return a ClientDetailsNotFound error if no name was returned" in {
          when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                CitizenDetails(
                  None,
                  None,
                  Some(LocalDate.parse("2000-01-01")),
                  None
                )
              )
            )
          )

          await(service.findClientDetails("PERSONAL-INCOME-RECORD", "AA000001B")) shouldBe Left(ClientDetailsNotFound)
        }
      }

      "the Citizen Details API returns an unsuccessful response" should {

        "return the same error given by the connector" in {
          when(mockClientDetailsConnector.getItsaCitizenDetails(eqTo(nino))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )

          await(service.findClientDetails("PERSONAL-INCOME-RECORD", "AA000001B")) shouldBe Left(ClientDetailsNotFound)
        }
      }
    }

    "the service is HMRC-CGT-PD" when {

      "the CGT subscription API returns a successful response" should {

        "return a ClientDetailsResponse with postcode as the known fact if country code is GB" in {
          when(mockClientDetailsConnector.getCgtSubscriptionDetails(eqTo[String]("XACGTP123456789"))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                CgtSubscriptionDetails(
                  "Erling Haal",
                  Some("AA11AA"),
                  "GB",
                  CgtTypeOfPerson.Individual
                )
              )
            )
          )

          val resultModel = ClientDetailsResponse(
            "Erling Haal",
            None,
            isOverseas = Some(false),
            Seq("AA11AA"),
            Some(PostalCode),
            clientType = Some("personal")
          )

          await(service.findClientDetails("HMRC-CGT-PD", "XACGTP123456789")) shouldBe Right(resultModel)
        }

        "return a ClientDetailsResponse with country code as the known fact if country code is not GB" in {
          when(mockClientDetailsConnector.getCgtSubscriptionDetails(eqTo[String]("XACGTP123456789"))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                CgtSubscriptionDetails(
                  "Erling Haal",
                  None,
                  "NO",
                  CgtTypeOfPerson.Trustee
                )
              )
            )
          )

          val resultModel = ClientDetailsResponse(
            "Erling Haal",
            None,
            isOverseas = Some(true),
            Seq("NO"),
            Some(CountryCode),
            clientType = Some("trust")
          )

          await(service.findClientDetails("HMRC-CGT-PD", "XACGTP123456789")) shouldBe Right(resultModel)
        }
      }

      "the Citizen Details API returns an unsuccessful response" should {

        "return the same error given by the connector" in {
          when(mockClientDetailsConnector.getCgtSubscriptionDetails(eqTo[String]("XACGTP123456789"))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )

          await(service.findClientDetails("HMRC-CGT-PD", "XACGTP123456789")) shouldBe Left(ClientDetailsNotFound)
        }
      }
    }

    "the service is HMRC-PPT-ORG" when {

      "the PPT subscription API returns a successful response" should {

        "return a ClientDetailsResponse if expected data is returned" in {
          when(mockClientDetailsConnector.getPptSubscriptionDetails(eqTo[String]("XAPPT0004567890"))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                PptSubscriptionDetails(
                  "Erling Haal",
                  LocalDate.parse("2020-01-01"),
                  None
                )
              )
            )
          )

          val resultModel = ClientDetailsResponse(
            "Erling Haal",
            None,
            isOverseas = None,
            Seq("2020-01-01"),
            Some(Date)
          )

          await(service.findClientDetails("HMRC-PPT-ORG", "XAPPT0004567890")) shouldBe Right(resultModel)
        }

        "return a ClientDetailsResponse if expected data is returned including a deregistered date" in {
          when(mockClientDetailsConnector.getPptSubscriptionDetails(eqTo[String]("XAPPT0004567890"))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                PptSubscriptionDetails(
                  "Erling Haal",
                  LocalDate.parse("2020-01-01"),
                  Some(LocalDate.parse("2021-01-01"))
                )
              )
            )
          )

          val resultModel = ClientDetailsResponse(
            "Erling Haal",
            Some(Deregistered),
            isOverseas = None,
            Seq("2020-01-01"),
            Some(Date)
          )

          await(service.findClientDetails("HMRC-PPT-ORG", "XAPPT0004567890")) shouldBe Right(resultModel)
        }
      }

      "the PPT subscription API returns an unsuccessful response" should {

        "return the same error given by the connector" in {
          when(mockClientDetailsConnector.getPptSubscriptionDetails(eqTo[String]("XAPPT0004567890"))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )

          await(service.findClientDetails("HMRC-PPT-ORG", "XAPPT0004567890")) shouldBe Left(ClientDetailsNotFound)
        }
      }
    }

    "the service is HMRC-CBC-ORG" when {

      "the CBC subscription API returns a successful response" should {

        "return a ClientDetailsResponse if expected data is returned" in {
          when(mockClientDetailsConnector.getCbcSubscriptionDetails(eqTo[String]("XACBC1234567890"))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                SimpleCbcSubscription(
                  Some("CFG Solutions"),
                  Seq(),
                  isGBUser = true,
                  Seq("test@email.com", "test2@email.com")
                )
              )
            )
          )

          val resultModel = ClientDetailsResponse(
            "CFG Solutions",
            None,
            isOverseas = Some(false),
            Seq("test@email.com", "test2@email.com"),
            Some(Email)
          )

          await(service.findClientDetails("HMRC-CBC-ORG", "XACBC1234567890")) shouldBe Right(resultModel)
        }

        "return a ClientDetailsNotFound error if no name is returned" in {
          when(mockClientDetailsConnector.getCbcSubscriptionDetails(eqTo[String]("XACBC1234567890"))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                SimpleCbcSubscription(
                  None,
                  Seq(),
                  isGBUser = true,
                  Seq("test@email.com")
                )
              )
            )
          )

          await(service.findClientDetails("HMRC-CBC-ORG", "XACBC1234567890")) shouldBe Left(ClientDetailsNotFound)
        }

        "return a ClientDetailsNotFound error if no emails are returned" in {
          when(mockClientDetailsConnector.getCbcSubscriptionDetails(eqTo[String]("XACBC1234567890"))(using any[RequestHeader])).thenReturn(
            Future.successful(
              Right(
                SimpleCbcSubscription(
                  Some("CFG Solutions"),
                  Seq(),
                  isGBUser = true,
                  Seq()
                )
              )
            )
          )

          await(service.findClientDetails("HMRC-CBC-ORG", "XACBC1234567890")) shouldBe Left(ClientDetailsNotFound)
        }
      }

      "the CBC subscription API returns an unsuccessful response" should {

        "return the same error given by the connector" in {
          when(mockClientDetailsConnector.getCbcSubscriptionDetails(eqTo[String]("XACBC1234567890"))(using any[RequestHeader])).thenReturn(
            Future.successful(Left(ClientDetailsNotFound))
          )

          await(service.findClientDetails("HMRC-CBC-ORG", "XACBC1234567890")) shouldBe Left(ClientDetailsNotFound)
        }
      }
    }

    "the service is HMRC-PILLAR2-ORG" when {

      "the Pillar2 API returns a successful response" should {

        "return a ClientDetailsResponse if client is inactive" in {
          when(mockClientDetailsConnector.getPillar2SubscriptionDetails(eqTo[String]("XAPLR2222222222"))(using any[RequestHeader]))
            .thenReturn(
              Future.successful(
                Right(
                  Pillar2Record(
                    "CFG Solutions",
                    "2020-01-01",
                    "GB",
                    inactive = true
                  )
                )
              )
            )

          val resultModel = ClientDetailsResponse(
            "CFG Solutions",
            Some(Inactive),
            isOverseas = Some(false),
            Seq("2020-01-01"),
            Some(Date)
          )

          await(service.findClientDetails("HMRC-PILLAR2-ORG", "XAPLR2222222222")) shouldBe Right(resultModel)
        }

        "return a ClientDetailsResponse if client is not inactive" in {
          when(mockClientDetailsConnector.getPillar2SubscriptionDetails(eqTo[String]("XAPLR2222222222"))(using any[RequestHeader]))
            .thenReturn(
              Future.successful(
                Right(
                  Pillar2Record(
                    "CFG Solutions",
                    "2020-01-01",
                    "DE",
                    inactive = false
                  )
                )
              )
            )

          val resultModel = ClientDetailsResponse(
            "CFG Solutions",
            None,
            isOverseas = Some(true),
            Seq("2020-01-01"),
            Some(Date)
          )

          await(service.findClientDetails("HMRC-PILLAR2-ORG", "XAPLR2222222222")) shouldBe Right(resultModel)
        }
      }

      "the Pillar2 API returns an unsuccessful response" should {

        "return the same error given by the connector" in {
          when(mockClientDetailsConnector.getPillar2SubscriptionDetails(eqTo[String]("XAPLR2222222222"))(using any[RequestHeader]))
            .thenReturn(Future.successful(Left(ClientDetailsNotFound)))

          await(service.findClientDetails("HMRC-PILLAR2-ORG", "XAPLR2222222222")) shouldBe Left(ClientDetailsNotFound)
        }
      }
    }
  }

  ".findClientDetailsByTaxIdentifier" when {
    "trusts-use-hip is enabled" should {
      "return data for URNs from HIP" in {
        val urn = Urn("XATRUST123456789")

        when(mockAppConfig.trustsUseHip).thenReturn(true)
        when(mockHipConnector.trustsAndEstatesAgentKnownFactCheck(eqTo(Left(urn)))(using any[RequestHeader])).thenReturn(
          Future.successful(Right("The Safety Trust"))
        )

        val resultModel = ClientDetailsResponse(
          "The Safety Trust",
          None,
          isOverseas = None,
          Seq(),
          None
        )

        await(service.findClientDetailsByTaxIdentifier(urn)) shouldBe Right(resultModel)
      }

      "return data for UTRs from HIP" in {
        val utr = Utr("1234567890")

        when(mockAppConfig.trustsUseHip).thenReturn(true)
        when(mockHipConnector.trustsAndEstatesAgentKnownFactCheck(eqTo(Right(utr)))(using any[RequestHeader])).thenReturn(
          Future.successful(Right("The Safety Trust"))
        )

        val resultModel = ClientDetailsResponse(
          "The Safety Trust",
          None,
          isOverseas = None,
          Seq(),
          None
        )

        await(service.findClientDetailsByTaxIdentifier(utr)) shouldBe Right(resultModel)
      }
    }

    "trusts-use-hip is disabled" should {
      "return data for URNs from DES" in {
        val urn = Urn("XATRUST123456789")

        when(mockAppConfig.trustsUseHip).thenReturn(false)
        when(mockClientDetailsConnector.getTrustName(eqTo[String]("XATRUST123456789"))(using any[RequestHeader])).thenReturn(
          Future.successful(Right("The Safety Trust"))
        )

        val resultModel = ClientDetailsResponse(
          "The Safety Trust",
          None,
          isOverseas = None,
          Seq(),
          None
        )

        await(service.findClientDetailsByTaxIdentifier(urn)) shouldBe Right(resultModel)
      }

      "return data for UTRs from DES" in {
        val utr = Urn("1234567890")

        when(mockAppConfig.trustsUseHip).thenReturn(false)
        when(mockClientDetailsConnector.getTrustName(eqTo[String]("1234567890"))(using any[RequestHeader])).thenReturn(
          Future.successful(Right("The Safety Trust"))
        )

        val resultModel = ClientDetailsResponse(
          "The Safety Trust",
          None,
          isOverseas = None,
          Seq(),
          None
        )

        await(service.findClientDetailsByTaxIdentifier(utr)) shouldBe Right(resultModel)
      }
    }

    "the tax identifier is not supported" should {
      "return a ClientDetailsNotFound error" in {
        val unknownIdentifier = new TaxIdentifier { override def value: String = "HMRC-UNKNOWN" }
        await(service.findClientDetailsByTaxIdentifier(unknownIdentifier)) shouldBe Left(ClientDetailsNotFound)
      }
    }
  }

}
