package dev.mars.peegeeq.api.async;

/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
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

import dev.mars.peegeeq.test.categories.TestCategories;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.junit5.VertxExtension;
import io.vertx.junit5.VertxTestContext;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link AsyncLoop}: a loop of asynchronous rounds must not grow the thread stack with the number
 * of rounds. A loop written as {@code step().compose(again -> loop())} nests one Future per round,
 * and when the last round finishes the completion passes back through every nested Future on one
 * thread; about 2,700 nested Futures overflowed a 1 MB event-loop stack (defect D47). The rounds
 * below run far past that depth.
 */
@Tag(TestCategories.CORE)
@ExtendWith(VertxExtension.class)
class AsyncLoopCoreTest {

    private static final int MANY_ROUNDS = 100_000;

    @Test
    void aStepThatAnswersFalseRunsOnce(VertxTestContext testContext) {
        AtomicInteger rounds = new AtomicInteger();
        AsyncLoop.repeatWhile(() -> {
                    rounds.incrementAndGet();
                    return Future.succeededFuture(false);
                })
                .onSuccess(v -> testContext.verify(() -> {
                    assertEquals(1, rounds.get());
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    void manyRoundsThatCompleteOnALaterEventLoopTurnFinish(Vertx vertx, VertxTestContext testContext) {
        AtomicInteger rounds = new AtomicInteger();
        AsyncLoop.repeatWhile(() -> {
                    Promise<Boolean> round = Promise.promise();
                    vertx.runOnContext(ignored -> round.complete(rounds.incrementAndGet() < MANY_ROUNDS));
                    return round.future();
                })
                .onSuccess(v -> testContext.verify(() -> {
                    assertEquals(MANY_ROUNDS, rounds.get());
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    void manyRoundsThatCompleteAtOnceFinish(VertxTestContext testContext) {
        AtomicInteger rounds = new AtomicInteger();
        AsyncLoop.repeatWhile(() -> Future.succeededFuture(rounds.incrementAndGet() < MANY_ROUNDS))
                .onSuccess(v -> testContext.verify(() -> {
                    assertEquals(MANY_ROUNDS, rounds.get());
                    testContext.completeNow();
                }))
                .onFailure(testContext::failNow);
    }

    @Test
    void aFailedRoundFailsTheLoopAndNoFurtherRoundRuns(Vertx vertx, VertxTestContext testContext) {
        AtomicInteger rounds = new AtomicInteger();
        IllegalStateException failure = new IllegalStateException("round 3 failed");
        AsyncLoop.repeatWhile(() -> {
                    Promise<Boolean> round = Promise.promise();
                    vertx.runOnContext(ignored -> {
                        if (rounds.incrementAndGet() == 3) {
                            round.fail(failure);
                        } else {
                            round.complete(true);
                        }
                    });
                    return round.future();
                })
                .onSuccess(v -> testContext.failNow(new AssertionError("A failed round must fail the loop")))
                .onFailure(error -> testContext.verify(() -> {
                    assertSame(failure, error);
                    assertEquals(3, rounds.get(), "No round may run after a failed one");
                    testContext.completeNow();
                }));
    }

    @Test
    void aStepThatThrowsFailsTheLoop(VertxTestContext testContext) {
        IllegalArgumentException thrown = new IllegalArgumentException("step threw");
        AsyncLoop.repeatWhile(() -> {
                    throw thrown;
                })
                .onSuccess(v -> testContext.failNow(new AssertionError("A throwing step must fail the loop")))
                .onFailure(error -> testContext.verify(() -> {
                    assertSame(thrown, error);
                    testContext.completeNow();
                }));
    }

    @Test
    void aStepThatReturnsNoFutureFailsTheLoop(VertxTestContext testContext) {
        AsyncLoop.repeatWhile(() -> null)
                .onSuccess(v -> testContext.failNow(new AssertionError("A step without a Future must fail the loop")))
                .onFailure(error -> testContext.verify(() -> {
                    assertInstanceOf(NullPointerException.class, error);
                    assertEquals("The loop step returned no Future", error.getMessage());
                    testContext.completeNow();
                }));
    }

    @Test
    void aRoundWithoutAnAnswerFailsTheLoop(VertxTestContext testContext) {
        AsyncLoop.repeatWhile(() -> Future.succeededFuture(null))
                .onSuccess(v -> testContext.failNow(new AssertionError("A round without an answer must fail the loop")))
                .onFailure(error -> testContext.verify(() -> {
                    assertInstanceOf(IllegalStateException.class, error);
                    assertEquals("The loop step answered neither true nor false", error.getMessage());
                    testContext.completeNow();
                }));
    }

    @Test
    void aMissingStepIsRefused() {
        NullPointerException refused = assertThrows(NullPointerException.class, () -> AsyncLoop.repeatWhile(null));
        assertEquals("step", refused.getMessage());
    }
}
