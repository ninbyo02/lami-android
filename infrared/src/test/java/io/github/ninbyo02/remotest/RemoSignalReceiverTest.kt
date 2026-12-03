package io.github.ninbyo02.remotest

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoSignalReceiverTest {
    private val signal = RemoSignal("us", 38, listOf(2400, 600, 1200, 600))

    @Test
    fun waitsThroughConfirmedRemo404AndEmptyResponseThenReturnsFirstSignal() {
        val time = FakeTime()
        var requests = 0
        val progress = mutableListOf<Long>()

        val result = time.await(
            receive = {
                when (requests++) {
                    0 -> throw httpError()
                    1 -> null
                    else -> signal
                }
            },
            onWaiting = { progress += it },
        )

        assertSame(signal, result)
        assertEquals(3, requests)
        assertEquals(listOf(500L, 500L), time.sleeps)
        assertEquals(listOf(0L, 500L, 1_000L), progress)
    }

    @Test
    fun returnsAnAlreadyBufferedSignalWithoutTryingToClearItOrWaiting() {
        val time = FakeTime()
        var requests = 0

        assertSame(signal, time.await(receive = { requests++; signal }))
        assertEquals(1, requests)
        assertTrue(time.sleeps.isEmpty())
    }

    @Test
    fun emptyResponsesStopAtDeadlineWithNoExtraRequestAndOnlyTheRemainingSleep() {
        val time = FakeTime()
        var requests = 0

        assertNull(time.await(receive = { requests++; null }, timeoutMillis = 1_200))

        assertEquals(3, requests)
        assertEquals(listOf(500L, 500L, 200L), time.sleeps)
        assertEquals(1_200L, time.elapsedMillis)
    }

    @Test
    fun repeatedConfirmed404StopsAtTheSameDeadlineAsAnEmptyResponse() {
        val time = FakeTime()
        var requests = 0

        assertNull(time.await(receive = { requests++; throw httpError() }, timeoutMillis = 1_000))

        assertEquals(2, requests)
        assertEquals(listOf(500L, 500L), time.sleeps)
    }

    @Test
    fun doesNotTreatUnconfirmed404OrDifferentHttpErrorsAsWaiting() {
        val errors = listOf(
            httpError(server = null),
            httpError(server = "nginx"),
            httpError(server = "NotRemo/1.0"),
            httpError(method = "POST"),
            httpError(status = 503),
            httpError().let {
                RemoException("Missing response", kind = RemoErrorKind.HTTP, httpStatus = 404)
            },
        )
        errors.forEach { expected ->
            val time = FakeTime()
            var requests = 0

            val thrown = assertThrows(RemoException::class.java) {
                time.await(receive = { requests++; throw expected })
            }

            assertSame(expected, thrown)
            assertEquals(1, requests)
            assertTrue(time.sleeps.isEmpty())
        }
    }

    @Test
    fun malformedResponseAndTransportFailuresAreSurfacedWithoutRetry() {
        listOf(
            RemoErrorKind.INVALID_RESPONSE,
            RemoErrorKind.TIMEOUT,
            RemoErrorKind.CONNECTION,
            RemoErrorKind.RESPONSE_TOO_LARGE,
        ).forEach { kind ->
            val time = FakeTime()
            val expected = RemoException("Original diagnosis", kind = kind)
            var requests = 0

            val thrown = assertThrows(RemoException::class.java) {
                time.await(receive = { requests++; throw expected })
            }

            assertSame(expected, thrown)
            assertEquals(1, requests)
            assertTrue(time.sleeps.isEmpty())
        }
    }

    @Test
    fun signalReturnedAfterTheDeadlineIsDiscardedWithoutAnotherRequest() {
        val time = FakeTime()
        var requests = 0

        assertNull(time.await(receive = {
            requests++
            time.advance(1_001)
            signal
        }, timeoutMillis = 1_000))

        assertEquals(1, requests)
        assertTrue(time.sleeps.isEmpty())
    }

    @Test
    fun requestDurationCountsAgainstTheWaitingBudget() {
        val time = FakeTime()
        var requests = 0

        assertNull(time.await(receive = {
            requests++
            time.advance(400)
            null
        }, timeoutMillis = 1_000))

        assertEquals(2, requests)
        assertEquals(listOf(500L), time.sleeps)
        assertEquals(1_300L, time.elapsedMillis)
    }

    @Test
    fun progressCallbackCannotStartARequestAfterTheDeadline() {
        val time = FakeTime()
        var requests = 0

        assertNull(time.await(
            receive = { requests++; signal },
            timeoutMillis = 1_000,
            onWaiting = { time.advance(1_000) },
        ))

        assertEquals(0, requests)
        assertTrue(time.sleeps.isEmpty())
    }

    @Test
    fun cancellationBeforeFirstRequestDoesNotTouchRemo() {
        val time = FakeTime()
        var requests = 0

        assertThrows(InterruptedException::class.java) {
            time.await(receive = { requests++; signal }, isCancelled = { true })
        }

        assertEquals(0, requests)
        assertTrue(time.sleeps.isEmpty())
    }

    @Test
    fun cancellationAfterInFlightRequestDiscardsItsSignal() {
        val time = FakeTime()
        var cancelled = false
        var requests = 0

        assertThrows(InterruptedException::class.java) {
            time.await(receive = { requests++; cancelled = true; signal }, isCancelled = { cancelled })
        }

        assertEquals(1, requests)
        assertTrue(time.sleeps.isEmpty())
    }

    @Test
    fun cancellationDuringWaitingDoesNotStartAnotherRequest() {
        val time = FakeTime()
        var requests = 0

        assertThrows(InterruptedException::class.java) {
            time.await(receive = { requests++; null }, isCancelled = { time.elapsedMillis >= 500 })
        }

        assertEquals(1, requests)
        assertEquals(listOf(500L), time.sleeps)
    }

    @Test
    fun anInterruptedThreadIsNotUsedForAnotherRequestAndKeepsItsInterruptFlag() {
        val time = FakeTime()
        var requests = 0
        Thread.currentThread().interrupt()
        try {
            assertThrows(InterruptedException::class.java) {
                time.await(receive = { requests++; signal })
            }
            assertEquals(0, requests)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
    }

    @Test
    fun anInterruptedSleepExitsImmediatelyWithoutAnotherRequest() {
        var requests = 0
        assertThrows(InterruptedException::class.java) {
            RemoSignalReceiver.awaitSignal(
                receive = { requests++; null },
                nanoTime = { 0L },
                sleep = { throw InterruptedException("Stopped") },
            )
        }
        assertEquals(1, requests)
    }

    @Test
    fun optedInTransportFailuresWaitOnceEachAndThenReturnTheFirstRealSignal() {
        val time = FakeTime()
        val connection = RemoException("Connection reset", kind = RemoErrorKind.CONNECTION)
        val timeout = RemoException("Read timed out", kind = RemoErrorKind.TIMEOUT)
        val observed = mutableListOf<RemoException>()
        var requests = 0

        val result = time.await(receive = {
            when (requests++) {
                0 -> throw connection
                1 -> throw timeout
                else -> signal
            }
        }, retryTransientFailures = true, onRecoverableError = { observed += it })

        assertSame(signal, result)
        assertEquals(listOf(connection, timeout), observed)
        assertEquals(3, requests)
        assertEquals(listOf(500L, 500L), time.sleeps)
    }

    @Test
    fun onlyExplicitOptInRetriesTheObservedIncompleteRemoJsonPrefix() {
        val expected = incompleteResponse()
        val strictTime = FakeTime()
        assertSame(expected, assertThrows(RemoException::class.java) {
            strictTime.await(receive = { throw expected })
        })
        assertTrue(strictTime.sleeps.isEmpty())

        val time = FakeTime()
        val errors = mutableListOf<RemoException>()
        var requests = 0
        assertSame(signal, time.await(receive = {
            if (requests++ == 0) throw expected
            signal
        }, retryTransientFailures = true, onRecoverableError = { errors += it }))
        assertEquals(listOf(expected), errors)
        assertEquals(2, requests)
        assertEquals(listOf(500L), time.sleeps)
    }

    @Test
    fun outerWhitespaceAndJsonMediaTypeParametersDoNotChangeTheObservedEmptyPrefix() {
        val time = FakeTime()
        val expected = incompleteResponse(body = " \n$INCOMPLETE_PREFIX\t", contentType = "application/json; charset=utf-8")
        var requests = 0
        assertSame(signal, time.await(receive = {
            if (requests++ == 0) throw expected
            signal
        }, retryTransientFailures = true))
        assertEquals(2, requests)
        assertEquals(listOf(500L), time.sleeps)
    }

    @Test
    fun optedInObservedTwentyFourKhzCaptureWaitsThenReturnsOnlyTheRealThirtyEightKhzSignal() {
        val time = FakeTime()
        val rejected = parsedResponseError(contentType = "application/json; charset=utf-8")
        val originalBody = rejected.response!!.body
        val observed = mutableListOf<RemoException>()
        var requests = 0
        val result = time.await(receive = {
            if (requests++ == 0) throw rejected
            signal
        }, retryTransientFailures = true, onRecoverableError = { observed += it })

        assertSame(signal, result)
        assertEquals(38, result!!.freq)
        assertEquals(2, requests)
        assertEquals(listOf(500L), time.sleeps)
        assertEquals(listOf(rejected), observed)
        assertEquals(OBSERVED_FREQ24_BODY, originalBody)
        assertEquals(originalBody, rejected.response!!.body)
        val parseError = rejected.cause as RemoSignalParseException
        assertEquals(RemoSignalParseError.INVALID_FIELD, parseError.kind)
        assertEquals("freq", parseError.field)
        // Recovery does not relax the parser, synthesize a 38 kHz version, or repair the raw body.
        assertThrows(RemoSignalParseException::class.java) { RemoSignal.parse(originalBody) }
    }

    @Test
    fun persistentOutOfRangeFrequencyStopsAtDeadlineAndPreservesTheLastTypedCauseAndRawReply() {
        val time = FakeTime()
        val observed = mutableListOf<RemoException>()
        var requests = 0
        val thrown = assertThrows(RemoException::class.java) {
            time.await(receive = { requests++; throw parsedResponseError() }, timeoutMillis = 1_200,
                retryTransientFailures = true, onRecoverableError = { observed += it })
        }
        assertEquals(3, requests)
        assertEquals(3, observed.size)
        assertSame(observed.last(), thrown)
        assertSame(observed.last().cause, thrown.cause)
        assertEquals(RemoErrorKind.INVALID_RESPONSE, thrown.kind)
        assertEquals(200, thrown.httpStatus)
        assertEquals(OBSERVED_FREQ24_BODY, thrown.response!!.body)
        assertEquals("Remo/1.0.79-gbbcb0e8", thrown.response!!.server)
        assertEquals(RemoSignalParseError.INVALID_FIELD, (thrown.cause as RemoSignalParseException).kind)
        assertEquals("freq", (thrown.cause as RemoSignalParseException).field)
        assertEquals(listOf(500L, 500L, 200L), time.sleeps)
        assertEquals(1_200L, time.elapsedMillis)
    }

    @Test
    fun observedOutOfRangeFrequencyIsFailFastWithoutExplicitReceiveRetryOptIn() {
        val time = FakeTime()
        val rejected = parsedResponseError()
        var requests = 0
        var callbacks = 0
        assertSame(rejected, assertThrows(RemoException::class.java) {
            time.await(receive = { requests++; throw rejected }, onRecoverableError = { callbacks++ })
        })
        assertEquals(1, requests)
        assertEquals(0, callbacks)
        assertTrue(time.sleeps.isEmpty())
    }

    @Test
    fun frequencyRecoveryRejectsUnconfirmedMetadataSyntaxErrorsAndDifferentTypedFields() {
        val errors = listOf(
            parsedResponseError(server = null),
            parsedResponseError(server = "nginx"),
            parsedResponseError(server = "NotRemo/1.0"),
            parsedResponseError(contentType = null),
            parsedResponseError(contentType = "text/plain"),
            parsedResponseError(contentType = "application/jsonp"),
            parsedResponseError(method = "POST"),
            parsedResponseError(status = 503),
            parsedResponseError(status = 404),
            parsedResponseError(httpStatus = null),
            parsedResponseError(httpStatus = 503),
            parsedResponseError(kind = RemoErrorKind.HTTP),
            parsedResponseError(body = "{\"format\":\"us\",\"freq\":24,\"data\":[60,"),
            parsedResponseError(body = "{\"format\":\"ms\",\"freq\":38,\"data\":[560,560]}"),
            parsedResponseError(body = "{\"format\":\"us\",\"freq\":38,\"data\":[]}"),
            parsedResponseError(body = "{\"format\":\"ms\",\"freq\":24,\"data\":[560,560]}"),
            parsedResponseError(body = "{\"format\":\"us\",\"freq\":\"24\",\"data\":[560,560]}"),
            parsedResponseError(body = "{\"format\":\"us\",\"freq\":24.5,\"data\":[560,560]}"),
            parsedResponseError(body = "{\"format\":\"us\",\"freq\":2147483648,\"data\":[560,560]}"),
            parsedResponseError(body = "{\"format\":\"us\",\"freq\":24,\"data\":[]}"),
            parsedResponseError(body = "{\"format\":\"us\",\"freq\":24,\"data\":[560,-1]}"),
            parsedResponseError(body = "{\"format\":\"us\",\"freq\":24,\"data\":[560,1.2]}"),
            parsedResponseError(body = "{\"format\":\"us\",\"freq\":24,\"data\":[2147483648]}"),
            parsedResponseError(body = "{\"format\":\"us\",\"freq\":24,\"data\":[560,560],\"unexpected\":true}"),
            parsedResponseError(body = "$OBSERVED_FREQ24_BODY {}"),
            parsedResponseError(body = "{\"format\":\"us\",\"data\":[560,560]}"),
            RemoException("Frequency error text is not a typed parser cause", cause = IllegalArgumentException("freq out of range"),
                kind = RemoErrorKind.INVALID_RESPONSE, httpStatus = 200,
                response = RemoHttpResponse("GET", 200, "application/json", "Remo/1.0", OBSERVED_FREQ24_BODY)),
        )
        errors.forEach { expected ->
            val time = FakeTime()
            var requests = 0
            var callbacks = 0
            assertSame(expected, assertThrows(RemoException::class.java) {
                time.await(receive = { requests++; throw expected }, retryTransientFailures = true,
                    onRecoverableError = { callbacks++ })
            })
            assertEquals(1, requests)
            assertEquals(0, callbacks)
            assertTrue(time.sleeps.isEmpty())
        }
    }

    @Test
    fun optInDoesNotRetryOtherMalformedBodiesOrUnconfirmedResponseMetadata() {
        val errors = listOf(
            incompleteResponse(server = null),
            incompleteResponse(server = "nginx"),
            incompleteResponse(server = "NotRemo/1.0"),
            incompleteResponse(method = "POST"),
            incompleteResponse(status = 503),
            incompleteResponse(status = 404),
            incompleteResponse(contentType = null),
            incompleteResponse(contentType = "text/plain"),
            incompleteResponse(contentType = "application/jsonp"),
            incompleteResponse(body = INCOMPLETE_PREFIX + "123"),
            incompleteResponse(body = INCOMPLETE_PREFIX + "123,"),
            incompleteResponse(body = INCOMPLETE_PREFIX + "]"),
            incompleteResponse(body = "{\"format\":\"us\",\"freq\":39,\"data\":["),
            incompleteResponse(body = "{\"format\":\"us\",\"freq\":38,\"data\":[0,"),
            incompleteResponse(body = "{\"format\":\"us\",\"freq\":38,\"data\": ["),
            incompleteResponse(body = "not JSON"),
            incompleteResponse(httpStatus = null),
            incompleteResponse(httpStatus = 503),
            incompleteResponse(kind = RemoErrorKind.HTTP),
            incompleteResponse(kind = RemoErrorKind.RESPONSE_TOO_LARGE),
            RemoException("No confirmed HTTP response", kind = RemoErrorKind.INVALID_RESPONSE, httpStatus = 200),
            RemoException("A POST timed out", kind = RemoErrorKind.TIMEOUT,
                response = RemoHttpResponse("POST", 200, "application/json", "Remo/1.0", INCOMPLETE_PREFIX)),
            RemoException("A POST connection reset", kind = RemoErrorKind.CONNECTION,
                response = RemoHttpResponse("POST", 200, "application/json", "Remo/1.0", INCOMPLETE_PREFIX)),
        )
        errors.forEach { expected ->
            val time = FakeTime()
            var requests = 0
            var callbacks = 0
            assertSame(expected, assertThrows(RemoException::class.java) {
                time.await(receive = { requests++; throw expected }, retryTransientFailures = true,
                    onRecoverableError = { callbacks++ })
            })
            assertEquals(1, requests)
            assertEquals(0, callbacks)
            assertTrue(time.sleeps.isEmpty())
        }
    }

    @Test
    fun repeatedTransportFailuresAtTheDeadlineExposeTheLatestCauseInsteadOfNoSignal() {
        val time = FakeTime()
        val errors = mutableListOf<RemoException>()
        var requests = 0
        val thrown = assertThrows(RemoException::class.java) {
            time.await(receive = {
                requests++
                throw RemoException("Connection failure $requests", kind = RemoErrorKind.CONNECTION)
            }, timeoutMillis = 1_200, retryTransientFailures = true, onRecoverableError = { errors += it })
        }
        assertSame(errors.last(), thrown)
        assertEquals(3, requests)
        assertEquals(3, errors.size)
        assertEquals(listOf(500L, 500L, 200L), time.sleeps)
        assertEquals(1_200L, time.elapsedMillis)
    }

    @Test
    fun anIncompleteResponseArrivingAfterTheDeadlineKeepsItsCauseWithoutCallbackOrSleep() {
        val time = FakeTime()
        val expected = incompleteResponse()
        var requests = 0
        var callbacks = 0
        val thrown = assertThrows(RemoException::class.java) {
            time.await(receive = {
                requests++
                time.advance(1_001)
                throw expected
            }, timeoutMillis = 1_000, retryTransientFailures = true, onRecoverableError = { callbacks++ })
        }
        assertSame(expected, thrown)
        assertEquals(1, requests)
        assertEquals(0, callbacks)
        assertTrue(time.sleeps.isEmpty())
    }

    @Test
    fun realEmptyOrConfirmed404ClearsAnEarlierTransportFailure() {
        listOf(false, true).forEach { use404 ->
            val time = FakeTime()
            var requests = 0
            var callbacks = 0
            assertNull(time.await(receive = {
                if (requests++ == 0) throw RemoException("Timed out", kind = RemoErrorKind.TIMEOUT)
                if (use404) throw httpError()
                null
            }, timeoutMillis = 1_200, retryTransientFailures = true, onRecoverableError = { callbacks++ }))
            assertEquals(3, requests)
            assertEquals(1, callbacks)
            assertEquals(listOf(500L, 500L, 200L), time.sleeps)
        }
    }

    @Test
    fun recoveryUsesOnePollingBackoffAtMostFiveHundredMilliseconds() {
        listOf(125L to 125L, 2_000L to 500L).forEach { (interval, expectedSleep) ->
            val time = FakeTime()
            var requests = 0
            assertSame(signal, time.await(receive = {
                if (requests++ == 0) throw RemoException("Timed out", kind = RemoErrorKind.TIMEOUT)
                signal
            }, intervalMillis = interval, retryTransientFailures = true))
            assertEquals(2, requests)
            assertEquals(listOf(expectedSleep), time.sleeps)
        }
    }

    @Test
    fun cancellationInsideRecoveryCallbackWinsAndDoesNotBackOffOrRetry() {
        val time = FakeTime()
        var requests = 0
        var cancelled = false
        assertThrows(InterruptedException::class.java) {
            time.await(receive = {
                requests++
                throw RemoException("Connection reset", kind = RemoErrorKind.CONNECTION)
            }, isCancelled = { cancelled }, retryTransientFailures = true, onRecoverableError = {
                cancelled = true
                throw IllegalStateException("Cancelled callback")
            })
        }
        assertEquals(1, requests)
        assertTrue(time.sleeps.isEmpty())
    }

    @Test
    fun recoveryCallbackTimeCountsAgainstTheBudgetBeforeAnyBackoffOrNewRequest() {
        val time = FakeTime()
        val expected = incompleteResponse()
        var requests = 0
        assertSame(expected, assertThrows(RemoException::class.java) {
            time.await(receive = { requests++; throw expected }, timeoutMillis = 1_000,
                retryTransientFailures = true, onRecoverableError = { time.advance(1_000) })
        })
        assertEquals(1, requests)
        assertTrue(time.sleeps.isEmpty())
    }

    @Test
    fun aLateValidReplyAfterRecoveryIsDiscardedAndClearsTheOldTransportError() {
        val time = FakeTime()
        var requests = 0
        assertNull(time.await(receive = {
            if (requests++ == 0) throw RemoException("Timed out", kind = RemoErrorKind.TIMEOUT)
            time.advance(701)
            signal
        }, timeoutMillis = 1_200, retryTransientFailures = true))
        assertEquals(2, requests)
        assertEquals(listOf(500L), time.sleeps)
    }

    private fun httpError(
        server: String? = "Remo/1.0.79-gbbcb0e8",
        method: String = "GET",
        status: Int = 404,
    ) = RemoException(
        "Original HTTP $status diagnosis",
        kind = RemoErrorKind.HTTP,
        httpStatus = status,
        response = RemoHttpResponse(method, status, "text/plain", server, ""),
    )

    private fun incompleteResponse(
        server: String? = "Remo/1.0.79-gbbcb0e8",
        method: String = "GET",
        status: Int = 200,
        contentType: String? = "application/json",
        body: String = INCOMPLETE_PREFIX,
        httpStatus: Int? = status,
        kind: RemoErrorKind = RemoErrorKind.INVALID_RESPONSE,
    ) = RemoException("Incomplete Remo response", kind = kind, httpStatus = httpStatus,
        response = RemoHttpResponse(method, status, contentType, server, body))

    /** Builds the actual client's typed parser failure instead of imitating a message string. */
    private fun parsedResponseError(
        server: String? = "Remo/1.0.79-gbbcb0e8",
        method: String = "GET",
        status: Int = 200,
        contentType: String? = "application/json",
        body: String = OBSERVED_FREQ24_BODY,
        httpStatus: Int? = status,
        kind: RemoErrorKind = RemoErrorKind.INVALID_RESPONSE,
    ): RemoException {
        val parseError = assertThrows(RemoSignalParseException::class.java) { RemoSignal.parse(body) }
        return RemoException("Original receive diagnosis: ${parseError.message}", cause = parseError, kind = kind,
            httpStatus = httpStatus, response = RemoHttpResponse(method, status, contentType, server, body))
    }

    private class FakeTime {
        private var nanos = 91_234_567_890L
        private val start = nanos
        val sleeps = mutableListOf<Long>()
        val elapsedMillis: Long get() = (nanos - start) / 1_000_000

        fun advance(millis: Long) { nanos += millis * 1_000_000 }

        fun await(
            receive: () -> RemoSignal?,
            timeoutMillis: Long = 20_000,
            isCancelled: () -> Boolean = { false },
            onWaiting: (Long) -> Unit = {},
            intervalMillis: Long = 500,
            retryTransientFailures: Boolean = false,
            onRecoverableError: (RemoException) -> Unit = {},
        ): RemoSignal? = RemoSignalReceiver.awaitSignal(
            receive = receive,
            timeoutMillis = timeoutMillis,
            isCancelled = isCancelled,
            onWaiting = onWaiting,
            intervalMillis = intervalMillis,
            nanoTime = { nanos },
            sleep = { sleeps += it; advance(it) },
            retryTransientFailures = retryTransientFailures,
            onRecoverableError = onRecoverableError,
        )
    }

    private companion object {
        const val INCOMPLETE_PREFIX = "{\"format\":\"us\",\"freq\":38,\"data\":["
        const val OBSERVED_FREQ24_BODY = "{\"format\":\"us\",\"freq\":24,\"data\":[60,750,192,436,105,420,110,10657,80]}"
    }
}
