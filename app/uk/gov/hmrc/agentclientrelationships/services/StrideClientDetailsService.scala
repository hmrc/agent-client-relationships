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
import cats.implicits.*
import play.api.mvc.RequestHeader
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.connectors.AgentFiRelationshipConnector
import uk.gov.hmrc.agentclientrelationships.model.ActiveRelationship
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey
import uk.gov.hmrc.agentclientrelationships.model.PartialAuthRelationship
import uk.gov.hmrc.agentclientrelationships.model.Pending
import uk.gov.hmrc.agentclientrelationships.model.RelationshipFailureResponse
import uk.gov.hmrc.agentclientrelationships.model.clientDetails.*
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.MtdIt
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service.PersonalIncomeRecord
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Arn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.NinoType
import uk.gov.hmrc.agentclientrelationships.model.identifiers.NinoWithoutSuffix
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service
import uk.gov.hmrc.agentclientrelationships.model.stride.*
import uk.gov.hmrc.agentclientrelationships.repository.InvitationsRepository
import uk.gov.hmrc.agentclientrelationships.repository.PartialAuthRepository
import uk.gov.hmrc.domain.TaxIdentifier

import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

@Singleton
class StrideClientDetailsService @Inject() (
  invitationsRepository: InvitationsRepository,
  agentRecordService: AgentRecordService,
  findRelationshipsService: FindRelationshipsService,
  agentFiRelationshipConnector: AgentFiRelationshipConnector,
  partialAuthRepository: PartialAuthRepository,
  clientDetailsService: ClientDetailsService,
  validationService: ValidationService,
  appConfig: AppConfig
)(using ec: ExecutionContext) {

  def getClientDetailsWithChecks(
    ek: EnrolmentKey
  )(using request: RequestHeader): Future[Option[ClientDetailsStrideResponse]] = {

    val clientId: String = ek.oneTaxIdentifier().value
    val services = Seq(ek.service) ++ appConfig.supportingEnrolments.get(ek.service)

    for {
      invitations <- getNonSuspendedInvitations(clientId, services)
      clientName <- getClientName(
        invitations,
        ek.service,
        clientId
      )
      mActiveRel <- findActiveRelationship(ek.oneTaxIdentifier(), Service.forId(ek.service))
      mMainAgent <- findAgentDetails(mActiveRel)
      clientDetails = clientName.map(name =>
        ClientDetailsStrideResponse(
          name,
          invitations,
          mMainAgent
        )
      )
    } yield clientDetails
  }

  def findAllActiveRelationship(
    clientsRelationshipsRequest: ClientsRelationshipsRequest
  )(using request: RequestHeader): Future[Either[RelationshipFailureResponse, Seq[ActiveClientRelationship]]] =
    clientsRelationshipsRequest.clientRelationshipRequest
      .map {
        (crr: ClientRelationshipRequest) =>
          for {
            taxIdentifier <- EitherT.fromEither[Future](
              validationService.validateForTaxIdentifier(crr.clientIdType, crr.clientId)
            )
            activeRelationships <- EitherT(findAllActiveRelationshipForTaxId(taxIdentifier))
            clientAgentsData <- findAgentClientDataForRelationships(taxIdentifier, activeRelationships)
          } yield clientAgentsData._2
            .map(r =>
              ActiveClientRelationship(
                clientId = crr.clientId,
                clientName = clientAgentsData._1.name,
                arn = r.arn.value,
                agentName = r.agentName,
                service = r.service
              )
            )
      }
      .sequence
      .map(_.flatten)
      .value

  def findActiveIrvRelationships(
    nino: String
  )(using request: RequestHeader): Future[Either[RelationshipFailureResponse, IrvRelationships]] =
    (for {
      taxIdentifier <- EitherT.fromEither[Future](validationService.validateForTaxIdentifier(NinoType.id, nino))
      activeRelationships <- EitherT(agentFiRelationshipConnector.findIrvActiveRelationshipForClient(taxIdentifier.value))
        .leftFlatMap(recoverNotFoundRelationship)
      agentDetails <- findAgentNameForActiveRelationships(activeRelationships, taxIdentifier)
      clientDetails <- EitherT(clientDetailsService.findClientDetails("PERSONAL-INCOME-RECORD", nino))
        .leftFlatMap(convertClientDetailsError)
    } yield {
      IrvRelationships(
        clientDetails.name,
        nino,
        agentDetails.map { agent =>
          IrvAgent(agent.agentName, agent.arn.value)
        }
      )
    }).value

  private def findAgentClientDataForRelationships(
    taxIdentifier: TaxIdentifier,
    activeRelationships: Seq[ClientRelationship]
  )(using
    request: RequestHeader
  ): EitherT[
    Future,
    RelationshipFailureResponse,
    (ClientDetailsResponse, Seq[ClientRelationshipWithAgentName])
  ] =
    for {
      activeRelationshipsWithAgentName <- findAgentNameForActiveRelationships(
        activeRelationships,
        taxIdentifier: TaxIdentifier
      )
      clientDetails <- EitherT.right[RelationshipFailureResponse](
        findClientDetailsByTaxIdentifier(taxIdentifier)
      )
      clientDetailsWithNameFallback <- EitherT.right[RelationshipFailureResponse](
        if (clientDetails.name.nonEmpty)
          Future.successful(clientDetails)
        else
          activeRelationshipsWithAgentName.headOption match {
            case Some(relationship) =>
              clientDetailsService.getFriendlyName(relationship.service, taxIdentifier.value)
                .map(name => clientDetails.copy(name = name.getOrElse(clientDetails.name)))
            case None => Future.successful(clientDetails)
          }
      )
    } yield (clientDetailsWithNameFallback, activeRelationshipsWithAgentName)

  private def findAllActiveRelationshipForTaxId(
    taxIdentifier: TaxIdentifier
  )(using request: RequestHeader): Future[Either[RelationshipFailureResponse, Seq[ClientRelationship]]] =
    (
      taxIdentifier match {
        case NinoWithoutSuffix(_) =>
          (
            for {
              itsaActiveRelationships <- EitherT(
                findRelationshipsService.getAllActiveItsaRelationshipForClient(
                  nino = NinoWithoutSuffix(taxIdentifier.value),
                  activeOnly = true
                )
              )

              irvActiveRelationship <- EitherT(
                agentFiRelationshipConnector.findIrvActiveRelationshipForClient(taxIdentifier.value)
              ).leftFlatMap(recoverNotFoundRelationship)

              partialAuthAuthorisations <- EitherT.right[RelationshipFailureResponse](
                getPartialAuthAuthorisations(taxIdentifier)
              )

            } yield itsaActiveRelationships ++ irvActiveRelationship ++ partialAuthAuthorisations
          ).value

        case _ => findRelationshipsService.getAllRelationshipsForClient(taxIdentifier = taxIdentifier, activeOnly = true)

      }
    ).map(_.map(_.filter(_.isActive))) // additional filtering for IF

  private def recoverNotFoundRelationship(relationshipFailureResponse: RelationshipFailureResponse)(using
    ec: ExecutionContext
  ): EitherT[
    Future,
    RelationshipFailureResponse,
    Seq[ClientRelationship]
  ] =
    relationshipFailureResponse match {
      case RelationshipFailureResponse.RelationshipNotFound | RelationshipFailureResponse.RelationshipSuspended =>
        EitherT.rightT[Future, RelationshipFailureResponse](Seq.empty[ClientRelationship])
      case otherError => EitherT.leftT[Future, Seq[ClientRelationship]](otherError)

    }

  private def convertClientDetailsError(failureResponse: ClientDetailsFailureResponse): EitherT[
    Future,
    RelationshipFailureResponse,
    ClientDetailsResponse
  ] =
    failureResponse match {
      case ClientDetailsNotFound => EitherT.leftT[Future, ClientDetailsResponse](RelationshipFailureResponse.ClientDetailsNotFound)
      case ErrorRetrievingClientDetails(status, msg) =>
        EitherT.leftT[Future, ClientDetailsResponse](RelationshipFailureResponse.ErrorRetrievingClientDetails(status, msg))
    }

  def getPartialAuthAuthorisations(taxIdentifier: TaxIdentifier): Future[Seq[ClientRelationship]] =
    taxIdentifier match {
      case nino @ NinoWithoutSuffix(_) =>
        partialAuthRepository
          .findActiveForClient(nino)
          .map(
            _.map(pa =>
              ClientRelationship(
                arn = Arn(pa.arn),
                dateTo = None,
                dateFrom = Some(pa.lastUpdated.atZone(ZoneId.of("UTC")).toLocalDate),
                authProfile = None,
                isActive = true,
                relationshipSource = RelationshipSource.AcrPartialAuthRepo,
                service = Service.findById(pa.service)
              )
            )
          )
      case _ => Future.successful(Seq.empty[ClientRelationship])
    }

  def getPartialAuthsForNino(nino: NinoWithoutSuffix): Future[Seq[PartialAuthRelationship]] = partialAuthRepository
    .findActiveForClient(nino)

  private def findAgentNameForActiveRelationships(
    activeRelationships: Seq[ClientRelationship],
    taxIdentifier: TaxIdentifier
  )(using
    request: RequestHeader
  ): EitherT[
    Future,
    RelationshipFailureResponse,
    Seq[ClientRelationshipWithAgentName]
  ] =
    activeRelationships.map { ar =>
      for {
        agentDetails <- agentRecordService.getAgentRecordWithChecks(ar.arn).attemptT
          .leftMap(ex => RelationshipFailureResponse.ErrorRetrievingAgentDetails(ex.getMessage))
        service <- EitherT(
          validationService.validateAuthProfileToService(
            taxIdentifier,
            ar.authProfile,
            ar.relationshipSource,
            ar.service
          )
        )
      } yield ClientRelationshipWithAgentName(
        ar.arn,
        agentDetails.agencyDetails.agencyName,
        service.id,
        ar.dateTo,
        ar.dateFrom
      )
    }.sequence

  private def findClientDetailsByTaxIdentifier(taxIdentifier: TaxIdentifier)(using
    request: RequestHeader
  ): Future[ClientDetailsResponse] = clientDetailsService
    .findClientDetailsByTaxIdentifier(taxIdentifier)
    .map {
      case Left(_) =>
        ClientDetailsResponse(
          name = "",
          status = None,
          isOverseas = None,
          knownFacts = Seq.empty,
          knownFactType = None
        )
      case Right(clientDetails) => clientDetails
    }

  private def getNonSuspendedInvitations(
    clientId: String,
    services: Seq[String]
  )(using request: RequestHeader): Future[Seq[InvitationWithAgentName]] =
    for {
      invitations <- invitationsRepository.findAllBy(
        arn = None,
        services = services,
        clientIds = Seq(clientId),
        status = Some(Pending)
      )
      nonSuspended <- Future.sequence(
        invitations.map(i =>
          agentRecordService
            .getNonSuspendedAgentRecord(Arn(i.arn))
            .map {
              case Some(agentRecord) => Some(InvitationWithAgentName.fromInvitationAndAgentRecord(i, agentRecord))
              case None => None
            }
        )
      )
    } yield nonSuspended.flatten

  private def findActiveRelationship(
    taxIdentifier: TaxIdentifier,
    service: Service
  )(using request: RequestHeader): Future[Option[ActiveMainAgentRelationship]] =
    (taxIdentifier, service) match {
      case (_: NinoWithoutSuffix, MtdIt) =>
        for {
          partialAuth <- partialAuthRepository.findMainAgent(taxIdentifier.value)
          mRel <-
            if (partialAuth.isEmpty) {
              findRelationshipsService.getItsaRelationshipForClient(NinoWithoutSuffix(taxIdentifier.value), service)
            }
            else
              Future.successful(
                partialAuth.map(pa =>
                  ActiveRelationship(
                    Arn(pa.arn),
                    None,
                    None
                  )
                )
              )
          result = mRel.map(r => ActiveMainAgentRelationship(r.arn.value, service.id))
        } yield result

      case (_: NinoWithoutSuffix, PersonalIncomeRecord) =>
        for {
          irv <- agentFiRelationshipConnector.findIrvActiveRelationshipForClient(taxIdentifier.value).map(_.toOption)
          activeRel = irv.flatMap(_.headOption.map(r => ActiveMainAgentRelationship(r.arn.value, service.id)))
        } yield activeRel

      case _ =>
        for {
          mRel <- findRelationshipsService.getActiveRelationshipsForClient(taxIdentifier, service)
          mMainRel = mRel.map(rel => ActiveMainAgentRelationship(rel.arn.value, service.id))
        } yield mMainRel
    }

  private def findAgentDetails(
    mActiveRelationship: Option[ActiveMainAgentRelationship]
  )(using request: RequestHeader): Future[Option[ActiveMainAgent]] =
    mActiveRelationship.fold[Future[Option[ActiveMainAgent]]](Future.successful(None)) { activeRelationship =>
      agentRecordService
        .getAgentRecordWithChecks(Arn(activeRelationship.arn))
        .map(ar =>
          Some(
            ActiveMainAgent(
              ar.agencyDetails.agencyName,
              activeRelationship.arn,
              activeRelationship.service
            )
          )
        )
    }

  private def getClientName(
    invitations: Seq[InvitationWithAgentName],
    service: String,
    clientId: String
  )(using request: RequestHeader): Future[Option[String]] =
    for {
      fromInv <- Future.successful(invitations.headOption.map(i => i.clientName))
      result <-
        if (fromInv.isEmpty)
          clientDetailsService.findClientDetails(service, clientId).map(_.toOption).map(_.map(_.name))
        else
          Future.successful(fromInv)
    } yield result

  case class ActiveMainAgentRelationship(
    arn: String,
    service: String
  )

}
