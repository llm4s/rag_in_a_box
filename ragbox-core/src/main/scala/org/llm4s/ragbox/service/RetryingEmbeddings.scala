package org.llm4s.ragbox.service

import org.llm4s.error.CancelledError
import org.llm4s.llmconnect.config.EmbeddingProviderConfig
import org.llm4s.llmconnect.model.{EmbeddingRequest, EmbeddingResponse}
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.llmconnect.spi.{EmbeddingBuildContext, EmbeddingConfigContext, EmbeddingConfigSpec, EmbeddingProviderDescriptor, EmbeddingProviderSection, ProviderRegistry}
import org.llm4s.types.ProviderModelTypes.{ModelName, ProviderId}
import org.llm4s.types.Result
import org.slf4j.LoggerFactory

import scala.annotation.tailrec
import scala.concurrent.duration._

/**
 * Sends the request again after a temporary failure of `provider` (`isRetryable`). llm4s's embedding providers send it once,
 * and its `ReliableClient` is only for answer models.
 *
 * This is for questions. Somebody waits for the answer, and a search can do with keywords alone, so it soon gives up, also
 * when the provider asks for a long delay. Those that ragbox comes with do not pass that delay on yet (llm4s 1.1.0).
 * Documents do not need it: [[DocumentIngestion]] tries them again later.
 *
 * @param sleep waits between two calls
 * @param now   the time since any fixed moment
 */
final class RetryingEmbeddings(
  provider: EmbeddingProvider,
  sleep: FiniteDuration => Unit = delay => Thread.sleep(delay.toMillis),
  now: () => FiniteDuration = () => System.nanoTime().nanos
) extends EmbeddingProvider {
  import RetryingEmbeddings._

  override def embed(request: EmbeddingRequest): Result[EmbeddingResponse] = {
    val start = now()

    @tailrec def attempt(number: Int): Result[EmbeddingResponse] = provider.embed(request) match {
      case Left(error) if error.isRetryable && number < MaxAttempts =>
        val backoff = FirstDelay * (1L << (number - 1))
        val delay = error.retryAfter.fold(backoff)(_.max(backoff))
        if (delay > MaxWait - (now() - start)) Left(error)
        else {
          logger.warn(s"Embedding a question failed, trying again in ${delay.toMillis} ms: ${error.message}")
          CancelledError.attempt("embedding")(Right(sleep(delay))) match {
            case Left(cancelled) => Left(cancelled)
            case Right(_) => attempt(number + 1)
          }
        }
      case result => result
    }

    attempt(1)
  }
}

object RetryingEmbeddings {

  private val MaxAttempts = 3
  private val FirstDelay = 500.millis

  /** A retry that would begin later than this after the first call is not made. It does not limit how long a call takes. */
  private val MaxWait = 5.seconds

  private val logger = LoggerFactory.getLogger(classOf[RetryingEmbeddings])

  /** `registry`, in which the embedding provider `id` retries. */
  def in(registry: ProviderRegistry, id: String): ProviderRegistry =
    registry.findEmbedding(registry.canonicalEmbeddingId(id)).fold(registry)(found => registry.withEmbeddingProvider(new Descriptor(found)))

  private final class Descriptor(of: EmbeddingProviderDescriptor) extends EmbeddingProviderDescriptor {
    override def id: ProviderId = of.id
    override def aliases: Set[String] = of.aliases
    override def configSpec: EmbeddingConfigSpec = of.configSpec
    override def modelDimensions: Map[ModelName, Int] = of.modelDimensions
    override def dimensionsOf(model: ModelName): Option[Int] = of.dimensionsOf(model)
    override def buildConfig(section: EmbeddingProviderSection, context: EmbeddingConfigContext): Result[EmbeddingProviderConfig] =
      of.buildConfig(section, context)
    override def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext): Result[EmbeddingProvider] =
      of.build(config, context).map(new RetryingEmbeddings(_))
  }
}
