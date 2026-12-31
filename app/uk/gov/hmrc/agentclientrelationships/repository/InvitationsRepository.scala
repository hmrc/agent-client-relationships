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

package uk.gov.hmrc.agentclientrelationships.repository

import org.mongodb.scala.Observable
import org.mongodb.scala.bson.BsonValue
import org.mongodb.scala.bson.conversions
import org.mongodb.scala.model.Accumulators.addToSet
import org.mongodb.scala.model.Aggregates.facet
import org.mongodb.scala.model.Filters.*
import org.mongodb.scala.model.Updates.combine
import org.mongodb.scala.model.Updates.set
import org.mongodb.scala.model.*
import play.api.libs.json.Format
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.model.*
import uk.gov.hmrc.agentclientrelationships.model.identifiers.ClientIdentifier.ClientId
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Arn
import uk.gov.hmrc.agentclientrelationships.model.identifiers.NinoWithoutSuffix
import uk.gov.hmrc.agentclientrelationships.model.identifiers.Service
import uk.gov.hmrc.agentclientrelationships.model.invitation.CancelInvitationResponse
import uk.gov.hmrc.agentclientrelationships.model.invitation.CancelInvitationResponse.*
import uk.gov.hmrc.agentclientrelationships.repository.FieldKeys.*
import uk.gov.hmrc.agentclientrelationships.util.CryptoUtil.encryptedString
import uk.gov.hmrc.agentclientrelationships.util.PlayMongoMigrations
import uk.gov.hmrc.agentclientrelationships.util.RequestAwareLogging
import uk.gov.hmrc.crypto.Decrypter
import uk.gov.hmrc.crypto.Encrypter
import uk.gov.hmrc.crypto.Hasher
import uk.gov.hmrc.crypto.PlainText
import uk.gov.hmrc.crypto.Scrambled
import uk.gov.hmrc.crypto.Verifier
import uk.gov.hmrc.mongo.MongoComponent
import uk.gov.hmrc.mongo.play.json.Codecs
import uk.gov.hmrc.mongo.play.json.PlayMongoRepository

import java.net.URLDecoder
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

object FieldKeys {

  val arnHashKey: String = "arnHash"
  val invitationIdKey: String = "invitationId"
  val suppliedClientIdKey: String = "suppliedClientId"
  val suppliedClientIdHashKey: String = "suppliedClientIdHash"
  val suppliedClientIdTypeKey: String = "suppliedClientIdType"
  val serviceKey: String = "service"
  val statusKey: String = "status"
  val clientNameKey: String = "clientName"
  val clientNameHashKey: String = "clientNameHash"
  val expiryDateKey: String = "expiryDate"
  val warningEmaiSentKey: String = "warningEmailSent"
  val expiredEmailSentKey: String = "expiredEmailSent"
  val lastUpdatedKey: String = "lastUpdated"
  val relationshipEndedByKey: String = "relationshipEndedBy"

}

@Singleton
class InvitationsRepository @Inject() (
  val mongoComponent: MongoComponent,
  appConfig: AppConfig
)(using
  ec: ExecutionContext,
  @Named("aesGcm")
  crypto: Encrypter & Decrypter,
  hmac: Hasher & Verifier
)
extends PlayMongoRepository[Invitation](
  mongoComponent = mongoComponent,
  collectionName = "invitations",
  domainFormat = Invitation.mongoFormat,
  indexes = Seq(
    IndexModel(Indexes.ascending(arnHashKey), IndexOptions().name("arnHashIndex")),
    IndexModel(Indexes.ascending(invitationIdKey), IndexOptions().name("invitationIdIndex").unique(true)),
    IndexModel(
      Indexes.ascending(
        arnHashKey,
        serviceKey,
        suppliedClientIdHashKey
      ),
      IndexOptions()
        .partialFilterExpression(equal(statusKey, Codecs.toBson[InvitationStatus](Pending)))
        .name("uniquePendingIndex")
        .unique(true)
    ),
    InvitationsRepository.uniquePendingRoleIndex(
      "uniquePendingItsaRoleIndex",
      Service.MtdIt,
      Service.MtdItSupp
    ),
    InvitationsRepository.uniquePendingRoleIndex(
      "uniquePendingVatRoleIndex",
      Service.Vat,
      Service.VatSupp
    ),
    IndexModel(
      Indexes.ascending("created"),
      IndexOptions().name("timeToLive").expireAfter(appConfig.invitationsTtl, TimeUnit.DAYS)
    ),
    IndexModel(
      Indexes.compoundIndex(
        Indexes.ascending(arnHashKey),
        Indexes.descending("created")
      ),
      IndexOptions().name("arnCreatedIdx")
    ),
    IndexModel(Indexes.ascending(suppliedClientIdHashKey)),
    IndexModel(Indexes.ascending(statusKey)),
    IndexModel(Indexes.ascending(serviceKey)),
    IndexModel(Indexes.ascending(clientNameHashKey)),
    IndexModel(Indexes.ascending(statusKey, warningEmaiSentKey)),
    IndexModel(Indexes.ascending(statusKey, expiredEmailSentKey))
  ),
  replaceIndexes = true,
  extraCodecs = Seq(Codecs.playFormatCodec(MongoTrackRequestsResult.format), Codecs.playFormatCodec(Format.of[String].bimap(Scrambled.apply, _.value)))
)
with PlayMongoMigrations
with RequestAwareLogging {

  // scalastyle:off parameter.number
  def create(
    arn: String,
    service: Service,
    suppliedClientId: ClientId,
    clientName: String,
    agencyName: String,
    agencyEmail: String,
    expiryDate: LocalDate,
    clientType: Option[String]
  ): Future[Invitation] =
    val invitation = Invitation.createNew(
      arn,
      service,
      suppliedClientId,
      clientName,
      agencyName,
      agencyEmail,
      expiryDate,
      clientType
    )
    collection.insertOne(invitation).toFuture().map(_ => invitation)
  // scalastyle:on

  def findOneByIdForAgent(
    arn: String,
    invitationId: String
  ): Future[Option[Invitation]] = collection
    .find(combine(
      equal(arnHashKey, hmac.hash(PlainText(arn))),
      equal(invitationIdKey, invitationId)
    ))
    .first().toFutureOption()

  def cancelByIdForAgent(
    arn: String,
    invitationId: String
  ): Future[CancelInvitationResponse] =
    val filterById = equal(invitationIdKey, invitationId)

    collection.find(filterById).first().toFutureOption().flatMap {
      case None => Future.successful(NotFound)
      case Some(invitation) if invitation.status == Cancelled => Future.successful(AlreadyCancelled)
      case Some(invitation) if invitation.status != Pending => Future.successful(WrongInvitationStatus)
      case Some(invitation) if invitation.arn != arn => Future.successful(NoPermission)
      case Some(_) =>
        collection
          .updateOne(
            and(
              equal(arnHashKey, hmac.hash(PlainText(arn))),
              equal(invitationIdKey, invitationId),
              equal("status", Codecs.toBson[InvitationStatus](Pending))
            ),
            combine(
              set("status", Codecs.toBson[InvitationStatus](Cancelled)),
              set("lastUpdated", Instant.now())
            )
          )
          .toFuture()
          .map(_ => Success)
    }

  def findOneById(invitationId: String): Future[Option[Invitation]] = collection
    .find(equal(invitationIdKey, invitationId))
    .first().toFutureOption()

  def findAllBy(
    arn: Option[String] = None,
    services: Seq[String] = Nil,
    clientIds: Seq[String] = Nil,
    status: Option[InvitationStatus] = None
  ): Future[Seq[Invitation]] =
    if (arn.isEmpty && clientIds.isEmpty)
      Future.successful(Nil) // no user-specific identifiers were provided
    else
      collection
        .find(
          and(
            Seq(
              arn.map(a =>
                equal(arnHashKey, hmac.hash(PlainText(a)))
              ),
              if (services.nonEmpty)
                Some(in(serviceKey, services*))
              else
                None,
              if (clientIds.nonEmpty) {
                Some(in(suppliedClientIdHashKey, clientIds.map(getValidNinoWithoutSuffixOrClientId).map(c => hmac.hash(PlainText(c)))*))
              }
              else
                None,
              status.map(a => equal("status", Codecs.toBson[InvitationStatus](a)))
            ).flatten*
          )
        )
        .toFuture()

  def findAllForAgent(arn: String): Future[Seq[Invitation]] = collection.find(equal(arnHashKey, hmac.hash(PlainText(arn)))).toFuture()

  def findAllForAgentService(
    arn: String,
    services: Seq[String]
  ): Future[Seq[Invitation]] = collection
    .find(
      and(
        equal(arnHashKey, hmac.hash(PlainText(arn))),
        in(serviceKey, services*)
      )
    )
    .toFuture()

  def findAllForAgent(
    arn: String,
    services: Seq[String],
    clientIds: Seq[String]
  ): Future[Seq[Invitation]] = collection
    .find(
      and(
        equal(arnHashKey, hmac.hash(PlainText(arn))),
        in(serviceKey, services*),
        in(
          suppliedClientIdHashKey,
          clientIds.map(_.replaceAll(" ", "")).map(getValidNinoWithoutSuffixOrClientId).map(c => hmac.hash(PlainText(c)))*
        )
      )
    )
    .toFuture()

  def updateStatus(
    invitationId: String,
    status: InvitationStatus,
    timestamp: Option[Instant] = None
  ): Future[Invitation] = collection
    .findOneAndUpdate(
      equal(invitationIdKey, invitationId),
      combine(set("status", Codecs.toBson(status)), set("lastUpdated", timestamp.getOrElse(Instant.now()))),
      FindOneAndUpdateOptions().returnDocument(ReturnDocument.AFTER)
    )
    .toFutureOption()
    .map(_.getOrElse(throw new RuntimeException(s"Could not find an invitation with invitationId '$invitationId'")))

  def deauthAcceptedInvitations(
    service: String,
    optArn: Option[String],
    clientId: String,
    invitationIdToIgnore: Option[String],
    relationshipEndedBy: String,
    timestamp: Instant = Instant.now()
  ): Future[Boolean] = collection
    .updateMany(
      and(
        Seq(
          Some(in(
            statusKey,
            Codecs.toBson[InvitationStatus](Accepted),
            Codecs.toBson[InvitationStatus](PartialAuth)
          )),
          Some(equal(serviceKey, service)),
          Some(equal(suppliedClientIdHashKey, hmac.hash(PlainText(getValidNinoWithoutSuffixOrClientId(clientId))))),
          optArn.map(a =>
            equal(arnHashKey, hmac.hash(PlainText(a)))
          ),
          invitationIdToIgnore
            .map(id => notEqual(invitationIdKey, id))
        ).flatten*
      ),
      combine(
        set(statusKey, Codecs.toBson[InvitationStatus](DeAuthorised)),
        set(lastUpdatedKey, timestamp),
        set(relationshipEndedByKey, relationshipEndedBy)
      ),
      UpdateOptions()
    )
    .toFuture()
    .map(_.getModifiedCount > 0)

  def updatePartialAuthToAcceptedStatus(
    arn: Arn,
    service: String,
    nino: NinoWithoutSuffix
  ): Future[Boolean] = collection
    .updateOne(
      and(
        equal(arnHashKey, hmac.hash(PlainText(arn.value))),
        equal(suppliedClientIdHashKey, hmac.hash(PlainText(nino.value))),
        equal(serviceKey, service),
        equal(statusKey, Codecs.toBson[InvitationStatus](PartialAuth))
      ),
      combine(
        set(statusKey, Codecs.toBson[InvitationStatus](Accepted)),
        set(lastUpdatedKey, Instant.now)
      )
    )
    .toFuture()
    .map(_.getModifiedCount == 1L)

  def updateInvitations(
    service: String,
    clientId: String,
    clientIdType: String,
    newService: String,
    newClientId: String,
    newClientIdType: String
  ): Future[Boolean] = collection
    .updateMany(
      and(
        equal(serviceKey, service),
        equal(suppliedClientIdHashKey, hmac.hash(PlainText(clientId))),
        equal("suppliedClientIdType", clientIdType)
      ),
      combine(
        set(serviceKey, newService),
        set(suppliedClientIdKey, encryptedString(newClientId)),
        set(suppliedClientIdHashKey, hmac.hash(PlainText(newClientId))),
        set("suppliedClientIdType", newClientIdType)
      )
    )
    .toFuture()
    .map(_.getModifiedCount > 0)

  private def makeTrackRequestsFilters(
    statusFilter: Option[String],
    clientName: Option[String]
  ): conversions.Bson = Aggregates.filter(
    and(
      statusFilter
        .map(status =>
          if (status == "Accepted")
            or(equal(statusKey, status), equal(statusKey, PartialAuth.toString))
          else
            equal(statusKey, status)
        )
        .getOrElse(Filters.exists(statusKey)),
      clientName
        .map(name => equal(clientNameHashKey, hmac.hash(PlainText(URLDecoder.decode(name, "UTF-8")))))
        .getOrElse(Filters.exists(clientNameKey))
    )
  )

  def trackRequests(
    arn: String,
    statusFilter: Option[String],
    clientName: Option[String],
    pageNumber: Int,
    pageSize: Int
  ): Future[TrackRequestsResult] =
    val filters = makeTrackRequestsFilters(statusFilter, clientName)
    val fullAggregatePipeline = Seq(
      Aggregates.filter(equal(arnHashKey, hmac.hash(PlainText(arn)))),
      Aggregates.sort(Sorts.descending("created")),
      facet(
        Facet(
          "clientNamesFacet",
          Aggregates.group("$clientNameHash", Accumulators.first("clientName", "$clientName")),
          Aggregates.group(null, addToSet("clientNames", "$clientName"))
        ),
        Facet("availableFiltersFacet", Aggregates.group(null, addToSet("availableFilters", "$status"))),
        Facet(
          "totalResultsFacet",
          filters,
          Aggregates.count("count")
        ),
        Facet(
          "requests",
          filters,
          Aggregates.skip((pageNumber - 1) * pageSize),
          Aggregates.limit(pageSize)
        )
      )
    )
    for {
      results <- collection
        .aggregate[MongoTrackRequestsResult](fullAggregatePipeline)
        .toFuture()
        .map(_.headOption.getOrElse(MongoTrackRequestsResult()))
    } yield TrackRequestsResult(
      requests = results.requests,
      clientNames = results.clientNamesFacet.headOption.map(_.clientNames.sorted).getOrElse(Nil),
      availableFilters = results.availableFiltersFacet.headOption.map(_.availableFilters.sorted).getOrElse(Nil),
      totalResults = results.totalResultsFacet.headOption.map(_.count).getOrElse(0),
      pageNumber = pageNumber,
      filtersApplied =
        (statusFilter, clientName) match {
          case (Some(f), Some(c)) => Some(Map("statusFilter" -> f, "clientFilter" -> c))
          case (Some(f), None) => Some(Map("statusFilter" -> f))
          case (None, Some(c)) => Some(Map("clientFilter" -> c))
          case _ => None
        }
    )

  def findAllForWarningEmail: Observable[WarningEmailAggregationResult] = {

    val aggregatePipeline = Seq(
      Aggregates.filter(
        and(
          equal(statusKey, Codecs.toBson[InvitationStatus](Pending)),
          equal(warningEmaiSentKey, false),
          lte(expiryDateKey, LocalDate.now().plusDays(5L)),
          gte(expiryDateKey, LocalDate.now())
        )
      ),
      Aggregates.group("$arnHash", addToSet("invitations", "$$ROOT"))
    )

    collection.aggregate[BsonValue](aggregatePipeline).map(Codecs.fromBson[WarningEmailAggregationResult])
  }

  def findAllForExpiredEmail: Observable[Invitation] = collection.find(
    and(
      equal(statusKey, Codecs.toBson[InvitationStatus](Pending)),
      equal(expiredEmailSentKey, false),
      lte(expiryDateKey, LocalDate.now())
    )
  )

  def updateWarningEmailSent(invitationId: String): Future[Boolean] = collection
    .updateOne(equal(invitationIdKey, invitationId), set(warningEmaiSentKey, true))
    .toFuture()
    .map(_.getModifiedCount == 1L)

  def updateExpiredEmailSent(invitationId: String): Future[Boolean] = collection
    .updateOne(equal(invitationIdKey, invitationId), set(expiredEmailSentKey, true))
    .toFuture()
    .map(_.getModifiedCount == 1L)

  private def getValidNinoWithoutSuffixOrClientId(clientId: String): String = {
    clientId match {
      case nino if NinoWithoutSuffix.isValid(nino) => NinoWithoutSuffix(nino).value
      case clientId => clientId
    }
  }

}

object InvitationsRepository {

  private def uniquePendingRoleIndex(
    name: String,
    main: Service,
    supporting: Service
  ): IndexModel = IndexModel(
    Indexes.ascending(arnHashKey, suppliedClientIdHashKey),
    IndexOptions()
      .name(name)
      .partialFilterExpression(and(
        equal(statusKey, Codecs.toBson[InvitationStatus](Pending)),
        in(
          serviceKey,
          main.id,
          supporting.id
        )
      ))
      .unique(true)
  )

  val endedByClient = "Client"
  val endedByHMRC = "HMRC"
  val endedByAgent = "Agent"

}
