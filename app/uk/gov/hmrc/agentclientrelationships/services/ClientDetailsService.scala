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

import cats.data.EitherT
import play.api.libs.json.Json
import play.api.mvc.RequestHeader
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.connectors.ClientDetailsConnector
import uk.gov.hmrc.agentclientrelationships.connectors.EnrolmentStoreProxyConnector
import uk.gov.hmrc.agentclientrelationships.connectors.HipConnector
import uk.gov.hmrc.agentclientrelationships.model.CitizenDetails
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey as LocalEnrolmentKey
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.ClientStatus.*
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.KnownFactType.*
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.*
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.cgt.CgtSubscriptionDetails
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.vat.VatCustomerDetails
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.MtdIt
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.MtdItSupp
import uk.gov.hmrc.agentclientrelationships.model.identifiers.*
import uk.gov.hmrc.agentclientrelationships.util.RequestAwareLogging
import uk.gov.hmrc.domain.TaxIdentifier

import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.util.control.NonFatal

@Singleton
class ClientDetailsService @Inject() (
  clientDetailsConnector: ClientDetailsConnector,
  es: EnrolmentStoreProxyConnector,
  hipConnector: HipConnector,
  validationService: ValidationService,
  appConfig: AppConfig
)(using ec: ExecutionContext)
extends RequestAwareLogging {

  private val countryNameToCode: Map[String, Seq[String]] = {
    val stream = getClass.getResourceAsStream("/country-codes.json")
    require(stream != null, "country-codes.json not found on the classpath")
    try Json.parse(stream).as[Map[String, Seq[String]]]
    finally stream.close()
  }

  private def toCountryCode(country: String)(implicit request: RequestHeader): Seq[String] = {
    countryNameToCode.get(country.trim.toUpperCase) match {
      case Some(countryCode) => countryCode
      case None =>
        logger.warn(s"Country name '$country' could not be mapped to ISO country code(s)") // continue anyway as might be supplied by api
        Seq(country)
    }
  }

  // Expands either of the ITSA clientIds to both NINO and MTDITID where possible
  // NINO is mandatory as we treat it as a primary ITSA identifier, it is the 'suppliedClientId' as this is the only one ever manually input by users
  // Sometimes we get MTDITID in requests (from APIs or client enrolments), requiring us to convert either of them into both
  def expandClientId(
    service: Service,
    clientId: TaxIdentifier
  )(using request: RequestHeader): Future[(TaxIdentifier, Option[TaxIdentifier])] =
    (service, clientId) match {
      case (MtdIt | MtdItSupp, nino @ NinoWithoutSuffix(_)) =>
        hipConnector.getMtdIdFor(nino).map {
          case Some(mtdId) => (nino, Some(mtdId))
          case None => (clientId, None)
        }
      case (MtdIt | MtdItSupp, mtdId @ MtdItId(_)) =>
        hipConnector.getNinoFor(mtdId).map {
          case Some(nino) => (nino, Some(mtdId))
          case None => throw new RuntimeException(s"NINO not found for MTDITID: ${mtdId.value}")
        }
      case _ => Future.successful((clientId, None))
      // TODO the way this is used will fail for enrolments with multiple identifiers unless they are looked up as part of this code. Potentially merge this logic with the client id validation code?
    }

  def findClientDetailsByTaxIdentifier(
    taxIdentifier: TaxIdentifier
  )(using request: RequestHeader): Future[Either[ClientDetailsFailureResponse, ClientDetailsResponse]] =
    taxIdentifier match {
      case NinoWithoutSuffix(nino) => EitherT(getItsaClientDetails(nino)).orElse(EitherT(getIrvClientDetails(nino))).value
      case Vrn(vrn) => getVatClientDetails(vrn)
      case utr: Utr => getTrustClientDetails(Right(utr))
      case urn: Urn => getTrustClientDetails(Left(urn))
      case CgtRef(cgtRef) => getCgtClientDetails(cgtRef)
      case PptRef(pptRef) => getPptClientDetails(pptRef)
      case CbcId(cbcId) => getCbcClientDetails(cbcId)
      case PlrId(plrId) => getPillar2ClientDetails(plrId)
      case _ => Future.successful(Left(ClientDetailsNotFound))
    }

  def findClientDetails(
    service: String,
    clientId: String,
    ignoreMissingClientDetails: Boolean = false
  )(using request: RequestHeader): Future[Either[ClientDetailsFailureResponse, ClientDetailsResponse]] = {
    val serviceId = service.toUpperCase(java.util.Locale.ROOT)
    val lookupService = appConfig.supportingToMainMap.getOrElse(serviceId, serviceId)
    val clientDetails =
      lookupService match {
        case "HMRC-MTD-IT" => getItsaClientDetails(clientId)
        case "HMRC-MTD-VAT" => getVatClientDetails(clientId)
        case "HMRC-TERS-ORG" => getTrustClientDetails(Right(Utr(clientId)))
        case "HMRC-TERSNT-ORG" => getTrustClientDetails(Left(Urn(clientId)))
        case "PERSONAL-INCOME-RECORD" => getIrvClientDetails(clientId)
        case "HMRC-CGT-PD" => getCgtClientDetails(clientId)
        case "HMRC-PPT-ORG" => getPptClientDetails(clientId)
        case "HMRC-CBC-ORG" => getCbcClientDetails(clientId)
        case "HMRC-PILLAR2-ORG" => getPillar2ClientDetails(clientId)
        case Service.HMRCMTDVATSUPP => Future.successful(Left(ClientDetailsNotFound))
      }

    clientDetails.flatMap {
      case Left(_) if ignoreMissingClientDetails && lookupService != Service.HMRCMTDVATSUPP =>
        getFriendlyName(serviceId, clientId).map { maybeName =>
          Right(
            ClientDetailsResponse(
              name = maybeName.getOrElse(""),
              status = None,
              isOverseas = None,
              knownFacts = Seq.empty,
              knownFactType = None
            )
          )
        }
      case result => Future.successful(result)
    }
  }

  private def getFriendlyName(
    service: String,
    clientId: String
  )(using request: RequestHeader): Future[Option[String]] =
    val serviceType = Service(service.toUpperCase)
    val suppliedId = serviceType.supportedSuppliedClientIdType.createUnderlying(clientId)

    // TODO: standardise this pattern across repo  TaxIdentifier/expandClientId/Validation

    expandClientId(serviceType, suppliedId).flatMap {
      case (_, None) if serviceType == MtdIt || serviceType == MtdItSupp =>
        logger.warn("Cannot look up the friendly name: no MTDITID found")
        Future.successful(None)

      case (suppliedId, maybeClientTaxId) =>
        maybeClientTaxId.getOrElse(suppliedId) match {
          case NinoWithoutSuffix(_) => Future.successful(None)

          case clientTaxId =>
            validationService
              .validateForEnrolmentKey(
                serviceType.id,
                clientTaxId.value,
                None
              )
              .flatMap(getFriendlyNameForDelegatedEnrolmentKey)
        }
    }

  private def getFriendlyNameForDelegatedEnrolmentKey(enrolKey: LocalEnrolmentKey)(using request: RequestHeader): Future[Option[String]] = {
    val friendlyName =
      for {
        maybeGroupId <- es.getDelegatedGroupIdsFor(enrolKey)
        maybeFriendlyName <-
          maybeGroupId.headOption match {
            case Some(groupId) => es.getFriendlyNameFor(enrolKey, groupId)
            case None => Future.successful(None)
          }
      } yield maybeFriendlyName

    friendlyName.recover { case NonFatal(ex) =>
      logger.warn(s"Could not retrieve friendly name for enrolment ${enrolKey.tag}: ${ex.getMessage}")
      None
    }
  }

  private def makeItsaOverseasResponse(
    countryCodes: Seq[String],
    name: String,
    factType: KnownFactType
  ): ClientDetailsResponse = ClientDetailsResponse(
    name = name,
    status = None,
    isOverseas = Some(true),
    knownFacts = countryCodes,
    knownFactType = Some(factType)
  )

  private def makeItsaUkResponse(
    postcode: String,
    name: String
  ): ClientDetailsResponse = ClientDetailsResponse(
    name = name,
    status = None,
    isOverseas = Some(false),
    knownFacts = Seq(postcode.replaceAll("\\s", "")),
    knownFactType = Some(PostalCode)
  )

  // using Citizen Details designatory details service returns country names
  // that includes UK countries
  // https://github.com/hmrc/citizen-details/blob/main/app/uk/gov/hmrc/citizendetails/model/nps/Address.scala#L17
  private def isUk(countryName: String) = List(
    "GREAT BRITAIN",
    "ENGLAND",
    "WALES",
    "NORTHERN IRELAND",
    "SCOTLAND"
  ).contains(countryName)

  // scalastyle:off cyclomatic.complexity
  private def getItsaClientDetails(nino: String)(using request: RequestHeader): Future[Either[ClientDetailsFailureResponse, ClientDetailsResponse]] = {
    for {
      itsaCitizenDetailsEither <- clientDetailsConnector.getItsaCitizenDetails(NinoWithoutSuffix(nino))
      finalResponse <-
        itsaCitizenDetailsEither match {
          case Left(_) => Future.successful(Left(ClientDetailsNotFound))
          case Right(citizenDetails) =>

            for {
              itsaDesignatoryDetailsEither <- clientDetailsConnector.getItsaDesignatoryDetails(NinoWithoutSuffix(nino))

              intermediateResponse <-
                itsaDesignatoryDetailsEither match {
                  case Left(_) => Future.successful(Left(ClientDetailsNotFound))
                  case Right(itsaDesignatoryDetails) =>
                    (
                      citizenDetails.name,
                      citizenDetails.saUtr,
                      itsaDesignatoryDetails.postCode.filter(_.trim.nonEmpty),
                      itsaDesignatoryDetails.country.filter(_.trim.nonEmpty)
                    ) match {
                      case (Some(name), Some(_), Some(postcode), Some(country)) if isUk(country) =>
                        Future.successful(Right(makeItsaUkResponse(postcode = postcode, name = name)))
                      case (Some(name), Some(_), _, Some(country)) if appConfig.overseasItsaEnabled && !isUk(country) =>
                        if (appConfig.overseasItsaBlockPartialAuth) {
                          hipConnector.getMtdIdFor(NinoWithoutSuffix(nino)).map {
                            case Some(_) =>
                              Right(makeItsaOverseasResponse(
                                countryCodes = toCountryCode(country),
                                name = name,
                                factType = CountryCode
                              ))
                            case None => Left(ClientDetailsNotFound)
                          }
                        }
                        else {
                          Future.successful(Right(makeItsaOverseasResponse(
                            countryCodes = toCountryCode(country),
                            name = name,
                            factType = CountryCode
                          )))
                        }
                      case (Some(_), Some(_), _, Some(country)) if !isUk(country) =>
                        // TODO REMOVE THIS CASE WHEN overseasItsaEnabled FEATURE SWITCH IS REMOVED
                        Future.successful(Left(ClientDetailsNotFound))
                      case (optName, Some(_), optPostcode, optCountry) if optName.isEmpty || optPostcode.isEmpty || optCountry.isEmpty =>
                        val missingFields =
                          List(
                            Option.when(optName.isEmpty)("Name"),
                            Option.when(optPostcode.isEmpty && optCountry.exists(isUk))("Post Code (UK Only)"),
                            Option.when(optCountry.isEmpty)("Country")
                          ).flatten
                        val msg = s"Missing required data from ITSA APIs: ${missingFields.mkString(", ")}"
                        logger.warn(msg)
                        Future.successful(Left(ErrorRetrievingClientDetails(200, msg)))
                      case _ => Future.successful(Left(ClientDetailsNotFound))
                    }

                }

            } yield intermediateResponse

        }

    } yield finalResponse
  }

  private def getVatClientDetails(vrn: String)(using
    request: RequestHeader
  ): Future[Either[ClientDetailsFailureResponse, ClientDetailsResponse]] = clientDetailsConnector
    .getVatCustomerInfo(vrn)
    .map {
      case Right(
            VatCustomerDetails(
              None,
              None,
              None,
              _,
              _
            )
          ) =>
        logger.warn("[getVatClientDetails] - No name was returned by the API")
        Left(ClientDetailsNotFound)
      case Right(
            details @ VatCustomerDetails(
              _,
              _,
              _,
              optEffectiveRegDate,
              _
            )
          ) =>
        val clientName = details.tradingName.getOrElse(details.organisationName.getOrElse(details.individual.get.name))
        val clientStatus =
          if (details.isInsolvent)
            Some(Insolvent)
          else
            None
        // APB-12466 Agreed to ignore the date the client enters if we do not have a date to compare it with
        Right(
          ClientDetailsResponse(
            clientName,
            clientStatus,
            None,
            optEffectiveRegDate.map(date => Seq(date.toString)).getOrElse(Seq.empty),
            optEffectiveRegDate.map(_ => Date)
          )
        )
      case Left(err) => Left(err)
    }

  private def getTrustClientDetails(trustTaxIdentifier: Either[Urn, Utr])(using
    request: RequestHeader
  ): Future[Either[ClientDetailsFailureResponse, ClientDetailsResponse]] = {
    val result =
      if (appConfig.trustsUseHip)
        hipConnector.trustsAndEstatesAgentKnownFactCheck(trustTaxIdentifier)
      else
        clientDetailsConnector.getTrustName(trustTaxIdentifier.merge.value)

    result
      .map {
        case Right(name) =>
          Right(
            ClientDetailsResponse(
              name,
              None,
              None,
              Seq(),
              None
            )
          )
        case Left(err) => Left(err)
      }
  }

  private def getIrvClientDetails(nino: String)(using
    request: RequestHeader
  ): Future[Either[ClientDetailsFailureResponse, ClientDetailsResponse]] = clientDetailsConnector
    .getItsaCitizenDetails(NinoWithoutSuffix(nino))
    .map {
      case Right(
            details @ CitizenDetails(
              _,
              _,
              Some(dateOfBirth),
              _
            )
          ) =>
        details.name match {
          case Some(name) =>
            Right(
              ClientDetailsResponse(
                name,
                None,
                None,
                Seq(dateOfBirth.toString),
                Some(Date)
              )
            )
          case None =>
            logger.warn("[getIrvClientDetails] - No name was returned by the API")
            Left(ClientDetailsNotFound)
        }
      case Right(_) =>
        logger.warn("[getIrvClientDetails] - No date of birth was returned by the API")
        Left(ClientDetailsNotFound)
      case Left(err) => Left(err)
    }

  private def getCgtClientDetails(cgtRef: String)(using
    request: RequestHeader
  ): Future[Either[ClientDetailsFailureResponse, ClientDetailsResponse]] = clientDetailsConnector
    .getCgtSubscriptionDetails(cgtRef)
    .map {
      case Right(
            CgtSubscriptionDetails(
              name,
              Some(postcode),
              countryCode,
              typeOfPerson
            )
          ) if countryCode.toUpperCase == "GB" =>
        Right(
          ClientDetailsResponse(
            name,
            None,
            Some(false),
            Seq(postcode.replaceAll("\\s", "")),
            Some(PostalCode),
            clientType = Some(typeOfPerson.clientType)
          )
        )
      case Right(
            CgtSubscriptionDetails(
              _,
              None,
              countryCode,
              _
            )
          ) if countryCode.toUpperCase == "GB" =>
        logger.warn("[getCgtClientDetails] - No postcode was found on the clients record when the country code was GB")
        Left(ClientDetailsNotFound)
      case Right(
            CgtSubscriptionDetails(
              name,
              _,
              countryCode,
              typeOfPerson
            )
          ) =>
        Right(
          ClientDetailsResponse(
            name,
            None,
            Some(true),
            Seq(countryCode),
            Some(CountryCode),
            clientType = Some(typeOfPerson.clientType)
          )
        )
      case Left(err) => Left(err)
    }

  private def getPptClientDetails(pptRef: String)(using
    request: RequestHeader
  ): Future[Either[ClientDetailsFailureResponse, ClientDetailsResponse]] = clientDetailsConnector
    .getPptSubscriptionDetails(pptRef)
    .map {
      case Right(details) =>
        val isDeregistered = details.deregistrationDate.exists(deregDate => deregDate.isBefore(LocalDate.now))
        val status =
          if (isDeregistered)
            Some(Deregistered)
          else
            None
        Right(
          ClientDetailsResponse(
            details.customerName,
            status,
            None,
            Seq(details.dateOfApplication.toString),
            Some(Date)
          )
        )
      case Left(err) => Left(err)
    }

  private def getCbcClientDetails(cbcId: String)(using
    request: RequestHeader
  ): Future[Either[ClientDetailsFailureResponse, ClientDetailsResponse]] = clientDetailsConnector
    .getCbcSubscriptionDetails(cbcId)
    .map {
      case Right(details) =>
        (details.anyAvailableName, details.emails.nonEmpty) match {
          case (Some(name), true) =>
            Right(
              ClientDetailsResponse(
                name,
                None,
                Some(!details.isGBUser),
                details.emails,
                Some(Email)
              )
            )
          case _ =>
            logger.warn("[getCbcClientDetails] - Necessary client name and/or email data was missing")
            Left(ClientDetailsNotFound)
        }
      case Left(err) => Left(err)
    }

  private def getPillar2ClientDetails(plrId: String)(using
    request: RequestHeader
  ): Future[Either[ClientDetailsFailureResponse, ClientDetailsResponse]] = clientDetailsConnector
    .getPillar2SubscriptionDetails(plrId)
    .map {
      case Right(details) =>
        val status =
          if (details.inactive)
            Some(Inactive)
          else
            None
        val isOverseas = details.countryCode.toUpperCase != "GB"
        Right(
          ClientDetailsResponse(
            details.organisationName,
            status,
            Some(isOverseas),
            Seq(details.registrationDate),
            Some(Date)
          )
        )
      case Left(err) => Left(err)
    }

}
