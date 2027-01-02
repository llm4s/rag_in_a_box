package org.llm4s.ragbox.service

import org.llm4s.error.{CancelledError, ConfigurationError, EmbeddingError, LLMError, NetworkError, RateLimitError}
import org.llm4s.llmconnect.config.{EmbeddingModelConfig, EmbeddingProviderConfig}
import org.llm4s.llmconnect.model.{EmbeddingRequest, EmbeddingResponse}
import org.llm4s.llmconnect.provider.EmbeddingProvider
import org.llm4s.llmconnect.spi.{EmbeddingBuildContext, EmbeddingConfigContext, EmbeddingConfigSpec, EmbeddingProviderDescriptor, EmbeddingProviderSection, ProviderRegistry}
import org.llm4s.types.ProviderModelTypes.{BaseUrl, ModelName, ProviderId}
import org.llm4s.types.Result
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers

import scala.concurrent.duration._

/** When a question's embedding is tried again, and how long that may take. The clock is the test's own. */
class RetryingEmbeddingsSpec extends AnyFlatSpec with Matchers {

  private val fake = ProviderId("fake")
  private val question = EmbeddingRequest(Seq("question"), EmbeddingModelConfig(ModelName("model"), 2))
  private val embedded: Result[EmbeddingResponse] = Right(EmbeddingResponse(Seq(Seq(1.0, 0.0))))

  private def status(code: String): LLMError = EmbeddingError(Some(code), s"status $code", fake)

  /** A provider that gives `answers` in turn, each after `callTakes`, and then succeeds. */
  private final class Scripted(answers: Seq[LLMError], callTakes: FiniteDuration = Duration.Zero) {
    private var now: FiniteDuration = 1.hour
    private var left = answers
    var calls = 0
    var waits: Seq[FiniteDuration] = Nil

    val provider: EmbeddingProvider = _ => {
      calls += 1
      now += callTakes
      val answer = left.headOption.toLeft(()).flatMap(_ => embedded)
      left = left.drop(1)
      answer
    }

    def ask(): Result[EmbeddingResponse] =
      new RetryingEmbeddings(provider, delay => { waits :+= delay; now += delay }, () => now).embed(question)
  }

  "A temporary failure" should "be tried again twice, with a longer wait each time" in {
    val recovers = new Scripted(Seq(status("503"), NetworkError("connection reset", None, "http://fake")))
    recovers.ask() shouldBe embedded
    recovers.waits shouldBe Seq(500.millis, 1.second)

    val down = new Scripted(Seq("500", "502", "503", "504").map(status))
    down.ask() shouldBe Left(status("503"))
    down.calls shouldBe 3
  }

  it should "not be tried again once the question has waited long" in {
    // As when the provider does not answer until the request times out
    val slow = new Scripted(Seq(status("504")), callTakes = 2.minutes)
    slow.ask() shouldBe Left(status("504"))
    (slow.calls, slow.waits) shouldBe (1, Nil)
  }

  "A permanent failure, or a cancelled call" should "not be tried again" in {
    Seq(status("400"), status("401"), EmbeddingError(None, "not a vector", fake), CancelledError("embed")).foreach { error =>
      val provider = new Scripted(Seq(error))
      withClue(s"$error: ")((provider.ask(), provider.calls) shouldBe (Left(error), 1))
    }
  }

  "A rate limit" should "be waited for as long as the provider asks, if that is short" in {
    val short = new Scripted(Seq(RateLimitError(fake, 3.seconds), RateLimitError(fake, Duration.Zero)))
    short.ask() shouldBe embedded
    short.waits shouldBe Seq(3.seconds, 1.second)

    val noDelay = new Scripted(Seq(RateLimitError(fake)))
    noDelay.ask() shouldBe embedded
    noDelay.waits shouldBe Seq(500.millis)

    val long = new Scripted(Seq(RateLimitError(fake, 1.minute)))
    long.ask().left.map(_.retryAfter) shouldBe Left(Some(1.minute))
    (long.calls, long.waits) shouldBe (1, Nil)
  }

  "A call that is interrupted while it waits" should "end as cancelled, and leave the thread interrupted" in {
    var calls = 0
    val interrupted: EmbeddingProvider = _ => {
      calls += 1
      Thread.currentThread().interrupt()
      Left(status("503"))
    }
    val result = new RetryingEmbeddings(interrupted).embed(question)
    val flag = Thread.interrupted()
    result.left.map(_.getClass) shouldBe Left(classOf[CancelledError])
    (calls, flag) shouldBe (1, true)
  }

  "The registry with retries" should "keep all else of the provider, and the other providers" in {
    final class Provider(name: String) extends EmbeddingProviderDescriptor {
      override val id: ProviderId = ProviderId(name)
      override val aliases: Set[String] = Set(s"$name-alias")
      override val configSpec: EmbeddingConfigSpec = EmbeddingConfigSpec(requiresApiKey = true)
      override val modelDimensions: Map[ModelName, Int] = Map(ModelName("known") -> 7)
      override def dimensionsOf(model: ModelName): Option[Int] = Some(9)
      override def buildConfig(section: EmbeddingProviderSection, context: EmbeddingConfigContext): Result[EmbeddingProviderConfig] =
        Right(EmbeddingProviderConfig(id, BaseUrl("http://own.invalid"), ModelName("own")))
      override def build(config: EmbeddingProviderConfig, context: EmbeddingBuildContext): Result[EmbeddingProvider] =
        Left(ConfigurationError(s"${config.model.asString} cannot be built"))
    }
    val (used, other) = (new Provider("used"), new Provider("other"))
    val registry = RetryingEmbeddings.in(ProviderRegistry.ofEmbeddings(used, other), "used-alias")

    registry.embeddingIds shouldBe Seq("other", "used")
    registry.resolveEmbedding(ProviderId("other")) shouldBe Right(other)
    val retrying = registry.resolveEmbedding(ProviderId("used-alias")).fold(e => fail(e.message), identity)
    retrying should not be used
    (retrying.id, retrying.aliases, retrying.configSpec, retrying.modelDimensions) shouldBe
      (used.id, used.aliases, used.configSpec, used.modelDimensions)
    retrying.dimensionsOf(ModelName("known")) shouldBe Some(9)
    val config = retrying.buildConfig(EmbeddingProviderSection(), EmbeddingConfigContext(None))
    config.map(_.baseUrl.asUrl) shouldBe Right("http://own.invalid")
    config.flatMap(retrying.build(_, EmbeddingBuildContext())).left.map(_.message) shouldBe Left("own cannot be built")

    // An unknown provider is reported where the pipeline is built, as before
    RetryingEmbeddings.in(registry, "nosuch") shouldBe registry
  }
}
