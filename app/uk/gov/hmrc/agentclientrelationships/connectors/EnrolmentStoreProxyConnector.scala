/*
 * Copyright 2023 HM Revenue & Customs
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

package uk.gov.hmrc.agentclientrelationships.connectors

import org.apache.pekko.Done
import uk.gov.hmrc.agentclientrelationships.util.RequestAwareLogging
import play.api.http.Status
import play.api.libs.functional.syntax.*
import play.api.libs.json.Format
import play.api.libs.json.JsObject
import play.api.libs.json.JsPath
import play.api.libs.json.Json
import play.api.libs.ws.JsonBodyWritables.writeableOf_JsValue
import play.api.libs.json.OWrites
import play.api.libs.json.Reads
import play.api.mvc.RequestHeader
import sttp.model.Uri.UriContext
import uk.gov.hmrc.agentclientrelationships.config.AppConfig
import uk.gov.hmrc.agentclientrelationships.model.EnrolmentKey
import uk.gov.hmrc.agentclientrelationships.support.RelationshipNotFound
import uk.gov.hmrc.agentclientrelationships.support.TaxIdentifierSupport.*
import uk.gov.hmrc.agentclientrelationships.util.RequestSupport.hc
import uk.gov.hmrc.agentclientrelationships.model.identifiers.*
import uk.gov.hmrc.domain.AgentCode
import uk.gov.hmrc.http.HttpReads.Implicits.*
import uk.gov.hmrc.http.HttpResponse
import uk.gov.hmrc.http.StringContextOps
import uk.gov.hmrc.http.UpstreamErrorResponse
import uk.gov.hmrc.http.client.HttpClientV2

import java.net.URL
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import javax.inject.Inject
import javax.inject.Singleton
import scala.concurrent.ExecutionContext
import scala.concurrent.Future

case class ES8Request(
  userId: String,
  `type`: String
)
object ES8Request:
  given writes: OWrites[ES8Request] = Json.writes[ES8Request]

case class ES2Response(enrolments: Seq[Enrolment])
object ES2Response:
  given format: Format[ES2Response] = Json.format[ES2Response]

case class ES5Response(
  service: String,
  friendlyName: String,
  identifiers: Seq[Identifier]
)
object ES5Response:
  given reads: Reads[ES5Response] =
    (
      (JsPath \ "service").read[String] and
        (JsPath \ "friendlyName").read[String].map(name => URLDecoder.decode(name, StandardCharsets.UTF_8)) and
        (JsPath \ "identifiers").read[Seq[Identifier]]
    )(ES5Response.apply)

case class ES19Request(friendlyName: String)
object ES19Request:
  given format: Format[ES19Request] = Json.format[ES19Request]

// Note: knownFacts accepts identifier or verifier (key/value object), but we only need by identifier
case class ES20Request(
  service: String,
  knownFacts: Seq[Identifier]
)
object ES20Request {

  given format: Format[ES20Request] = Json.format[ES20Request]
  def forCbcId(cbcId: String): ES20Request = ES20Request("HMRC-CBC-ORG", Seq(Identifier("cbcId", cbcId)))

}

@Singleton
class EnrolmentStoreProxyConnector @Inject() (
  httpClient: HttpClientV2,
  appConfig: AppConfig
)(using ec: ExecutionContext)
extends RequestAwareLogging {

  val espBaseUrl = appConfig.enrolmentStoreProxyUrl
  val teBaseUrl = appConfig.taxEnrolmentsUrl

  // ES1 - principal
  // TODO: Replace String with a dedicated type for GroupId to improve readability and make the method's purpose clearer
  def getPrincipalGroupIdFor(arn: Arn)(using request: RequestHeader): Future[String] = {
    val enrolmentKey = EnrolmentKey(s"HMRC-AS-AGENT~AgentReferenceNumber~${arn.value}")
    httpClient
      .get(url"$espBaseUrl/enrolment-store-proxy/enrolment-store/enrolments/$enrolmentKey/groups?type=principal")
      .execute[HttpResponse]
      .map { response =>
        response.status match {
          case Status.NO_CONTENT => throw RelationshipNotFound(s"UNKNOWN_${identifierNickname(arn)}")
          case Status.OK =>
            val groupIds = (response.json \ "principalGroupIds").as[Seq[String]]
            if (groupIds.isEmpty)
              throw RelationshipNotFound(s"UNKNOWN_${identifierNickname(arn)}")
            else {
              if (groupIds.lengthCompare(1) > 0)
                logger.warn(s"Multiple groupIds found for ${enrolmentKey.service}")
              groupIds.head
            }
          case other =>
            throw UpstreamErrorResponse(
              response.body,
              other,
              other
            )
        }

      }
  }

  // ES1 - delegated
  def getDelegatedGroupIdsFor(enrolmentKey: EnrolmentKey)(using request: RequestHeader): Future[Set[String]] = httpClient
    .get(url"$espBaseUrl/enrolment-store-proxy/enrolment-store/enrolments/$enrolmentKey/groups?type=delegated")
    .execute[HttpResponse]
    .map { response =>
      response.status match {
        case Status.OK => (response.json \ "delegatedGroupIds").as[Seq[String]].toSet
        case Status.NO_CONTENT => Set.empty
        case other =>
          throw UpstreamErrorResponse(
            response.body,
            other,
            other
          )
      }

    }

  // ES2 - delegated
  def getEnrolmentsAssignedToUser(
    userId: String,
    service: Option[String]
  )(using request: RequestHeader): Future[Seq[Enrolment]] = {

    val url: URL =
      uri"$espBaseUrl/enrolment-store-proxy/enrolment-store/users/$userId/enrolments"
        .withParams(Map("type" -> "delegated") ++ service.map(src => "service" -> src).toMap)
        .toJavaUri
        .toURL

    httpClient
      .get(url)
      .execute[HttpResponse]
      .map { response =>
        response.status match {
          case Status.OK =>
            response.json
              .as[ES2Response]
              .enrolments
              .filter(e => e.state.toLowerCase == "activated" || e.state.toLowerCase == "unknown")
          // Note: Checking for activation may be redundant as EACD API documentation claims:
          // "A delegated enrolment is always activated, it can never be non-activated."
          case Status.NO_CONTENT => Seq.empty
          case other =>
            throw UpstreamErrorResponse(
              response.body,
              other,
              other
            )
        }

      }
  }

  // ES3 - Query Enrolments allocated to a Group
  def getAgentReferenceNumberFor(groupId: String)(using request: RequestHeader): Future[Option[Arn]] = httpClient
    .get(
      url"$espBaseUrl/enrolment-store-proxy/enrolment-store/groups/$groupId/enrolments?type=principal"
    )
    .execute[HttpResponse]
    .map { response =>
      response.status match {
        case Status.OK =>
          (response.json \ "enrolments")
            .as[Seq[Enrolment]]
            .find(_.service == "HMRC-AS-AGENT")
            .flatMap(_.identifiers.find(_.key == "AgentReferenceNumber"))
            .map(i => Arn(i.value))
        case Status.NO_CONTENT => None
        case other =>
          throw UpstreamErrorResponse(
            response.body,
            other,
            other
          )
      }

    }

  // ES5
  def getFriendlyNameFor(
    enrolmentKey: EnrolmentKey,
    groupId: String
  )(using request: RequestHeader): Future[Option[String]] = httpClient
    .get(
      url"$espBaseUrl/enrolment-store-proxy/enrolment-store/groups/$groupId/enrolments/$enrolmentKey"
    )
    .execute[HttpResponse]
    .map { response =>
      response.status match {
        case Status.OK =>
          val enrolment = response.json.as[ES5Response]
          Option.when(
            enrolment.service == enrolmentKey.service &&
              enrolmentKey.identifiers.forall(enrolment.identifiers.contains)
          )(enrolment.friendlyName)
        case _ => None
      }

    }

  // ES8
  def allocateEnrolmentToAgent(
    groupId: String,
    userId: String,
    enrolmentKey: EnrolmentKey,
    agentCode: AgentCode
  )(using request: RequestHeader): Future[Done] = {
    val url = url"$teBaseUrl/tax-enrolments/groups/$groupId/enrolments/$enrolmentKey?legacy-agentCode=${agentCode.value}"
    httpClient
      .post(url)
      .withBody(Json.toJson(ES8Request(userId, "delegated")))
      .execute[HttpResponse]
      .map { response =>
        response.status match {
          case Status.CREATED => Done
          case other =>
            throw UpstreamErrorResponse(
              response.body,
              other,
              other
            )
        }
      }
  }

  // ES9
  def deallocateEnrolmentFromAgent(
    groupId: String,
    enrolmentKey: EnrolmentKey
  )(using request: RequestHeader): Future[Done] = {
    val url = url"$teBaseUrl/tax-enrolments/groups/$groupId/enrolments/${enrolmentKey.tag}"
    httpClient
      .delete(url)
      .execute[HttpResponse]
      .map { response =>
        response.status match {
          case Status.NO_CONTENT => Done
          case other =>
            throw UpstreamErrorResponse(
              response.body,
              other,
              other
            )
        }
      }
  }

  // ES19 - Update an enrolment's friendly name
  def updateEnrolmentFriendlyName(
    groupId: String,
    enrolmentKey: String,
    friendlyName: String
  )(using request: RequestHeader): Future[Unit] = httpClient
    .put(
      url"$espBaseUrl/enrolment-store-proxy/enrolment-store/groups/$groupId/enrolments/$enrolmentKey/friendly_name"
    )
    .withBody(Json.toJson(ES19Request(friendlyName)))
    .execute[HttpResponse]
    .map { response =>
      response.status match {
        case Status.NO_CONTENT =>
        case other =>
          throw UpstreamErrorResponse(
            response.body,
            other,
            other
          )
      }
    }

  // ES20 - query known facts by verifiers or identifiers
  def queryKnownFacts(
    service: Service,
    knownFacts: Seq[Identifier]
  )(using request: RequestHeader): Future[Option[Seq[Identifier]]] = httpClient
    .post(url"$espBaseUrl/enrolment-store-proxy/enrolment-store/enrolments")
    .withBody(Json.toJson(ES20Request(service.id, knownFacts)))
    .execute[HttpResponse]
    .map { response =>
      response.status match {
        case Status.OK =>
          (response.json \ "enrolments")
            .as[Seq[JsObject]]
            .headOption
            .map(obj => (obj \ "identifiers").as[Seq[Identifier]])
        // TODO: The endpoint shoulud return OK with empty list for that case
        case Status.NO_CONTENT => None
        case other =>
          throw UpstreamErrorResponse(
            response.body,
            other,
            other
          )
      }
    }

}
