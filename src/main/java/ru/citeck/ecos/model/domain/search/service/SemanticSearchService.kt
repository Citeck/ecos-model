package ru.citeck.ecos.model.domain.search.service

import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.annotation.PreDestroy
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import ru.citeck.ecos.context.lib.ctx.EcosContext
import ru.citeck.ecos.records3.RecordsService
import ru.citeck.ecos.records3.record.atts.dto.RecordAtts
import ru.citeck.ecos.records3.record.dao.query.dto.query.RecordsQuery
import ru.citeck.ecos.webapp.api.apps.EcosRemoteWebAppsApi
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

@Component
class SemanticSearchService(
    private val recordsService: RecordsService,
    private val ecosContext: EcosContext,
    private val remoteWebAppsApi: EcosRemoteWebAppsApi,
    @Value("\${ecos.model.search.semantic.timeout}")
    semanticSearchTimeout: Duration,
    @Value("\${ecos.model.search.semantic.maxConcurrentRequests}")
    semanticSearchMaxConcurrentRequests: Int
) {

    companion object {
        private const val RAG_APP_NAME = "rag"
        private const val RAG_SEARCH_SOURCE_ID = "rag/rag-search"

        internal val DEFAULT_TIMEOUT: Duration = Duration.ofSeconds(5)
        internal const val DEFAULT_MAX_CONCURRENT_REQUESTS = 10

        private val log = KotlinLogging.logger {}
    }

    internal val timeout: Duration = if (semanticSearchTimeout > Duration.ZERO) {
        semanticSearchTimeout
    } else {
        log.warn {
            "Invalid ecos.model.search.semantic.timeout=$semanticSearchTimeout; " +
                "falling back to default $DEFAULT_TIMEOUT"
        }
        DEFAULT_TIMEOUT
    }

    internal val maxConcurrentRequests: Int = if (semanticSearchMaxConcurrentRequests > 0) {
        semanticSearchMaxConcurrentRequests
    } else {
        log.warn {
            "Invalid ecos.model.search.semantic.maxConcurrentRequests=$semanticSearchMaxConcurrentRequests; " +
                "falling back to default $DEFAULT_MAX_CONCURRENT_REQUESTS"
        }
        DEFAULT_MAX_CONCURRENT_REQUESTS
    }

    private val timeoutMs: Long = this.timeout.toMillis().coerceAtLeast(1L)
    private val semaphore = Semaphore(this.maxConcurrentRequests)
    private val executor: ExecutorService = Executors.newThreadPerTaskExecutor(
        Thread.ofVirtual().name("semantic-search-", 0).factory()
    )

    internal fun availablePermits(): Int = semaphore.availablePermits()

    @PreDestroy
    fun destroy() {
        executor.shutdownNow()
    }

    fun <T> search(
        text: String,
        maxItemsForType: Int,
        workspaceId: String?,
        attsToRequest: Map<String, String>,
        recordMapper: (RecordAtts) -> T
    ): List<T> {
        if (workspaceId.isNullOrBlank()) {
            return emptyList()
        }
        val isRagAvailable = try {
            remoteWebAppsApi.isAppAvailable(RAG_APP_NAME)
        } catch (e: Exception) {
            log.error(e) { "Failed to check availability of '$RAG_APP_NAME' app for workspace '$workspaceId'" }
            return emptyList()
        }
        if (!isRagAvailable) {
            return emptyList()
        }
        if (!semaphore.tryAcquire()) {
            log.warn {
                "Semantic search concurrency limit ($maxConcurrentRequests) reached " +
                    "for workspace '$workspaceId'; skipping semantic search"
            }
            return emptyList()
        }

        val timedOut = AtomicBoolean(false)
        val future = try {
            val scopeData = ecosContext.getScopeData()
            executor.submit(
                Callable {
                    try {
                        ecosContext.newScope(scopeData).use {
                            executeQuery(text, maxItemsForType, workspaceId, attsToRequest, recordMapper)
                        }
                    } catch (e: Throwable) {
                        if (timedOut.get()) {
                            log.debug(e) {
                                "Late semantic search failure after timeout for workspace '$workspaceId'"
                            }
                        }
                        throw e
                    } finally {
                        semaphore.release()
                    }
                }
            )
        } catch (e: Throwable) {
            semaphore.release()
            if (e is Error) {
                throw e
            }
            log.warn(e) { "Failed to submit semantic search request for workspace '$workspaceId'" }
            return emptyList()
        }

        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            timedOut.set(true)
            log.warn {
                "Semantic search timed out after $timeout for workspace '$workspaceId'"
            }
            emptyList()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            log.warn(e) { "Semantic search interrupted while waiting for workspace '$workspaceId'" }
            emptyList()
        } catch (e: ExecutionException) {
            val cause = e.cause ?: e
            if (cause is Error) {
                throw cause
            }
            log.error(cause) { "Semantic search failed for workspace '$workspaceId'" }
            emptyList()
        } catch (e: Exception) {
            log.warn(e) { "Semantic search failed unexpectedly for workspace '$workspaceId'" }
            emptyList()
        }
    }

    private fun <T> executeQuery(
        text: String,
        maxItemsForType: Int,
        workspaceId: String,
        attsToRequest: Map<String, String>,
        recordMapper: (RecordAtts) -> T
    ): List<T> {
        val result = recordsService.query(
            RecordsQuery.create()
                .withSourceId(RAG_SEARCH_SOURCE_ID)
                .withQuery(
                    mapOf(
                        "text" to text,
                        "maxItemsForType" to maxItemsForType,
                        "workspaceId" to workspaceId,
                        "sourceType" to "ECOS"
                    )
                )
                .withMaxItems(maxItemsForType)
                .build(),
            attsToRequest
        )
        return result.getRecords().map(recordMapper)
    }
}
