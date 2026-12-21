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

import io.vertx.core.Future;
import io.vertx.core.Promise;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * Runs an asynchronous step again and again, until the step answers that the work is done.
 *
 * <p>Use it for any loop whose number of rounds depends on data or time: batches of a backlog,
 * pages of a replay, a poll until a deadline. Such a loop must not be written as
 * {@code step().compose(again -> again ? loop() : done)}. That form returns each round's Future
 * from the one before it, so it builds one nested Future per round. The stack does not grow while
 * the rounds run, but when the last round finishes, its completion passes back through every
 * nested Future in one call on one thread. About 2,700 nested Futures overflowed a 1 MB event-loop
 * stack (defect D47). Vert.x then logged nothing and the loop's Future never completed, so its
 * caller waited for ever.</p>
 *
 * <p>This loop holds one Future for the whole loop and completes it once. Each round is started
 * from the completion of the round before; no round's Future is returned to another. A round that
 * completes at once is followed by the next in a plain {@code while} loop, so a loop of such rounds
 * does not grow the stack either. It needs no Vert.x instance: a round that waits for I/O is
 * continued from the thread that completes it.</p>
 */
public final class AsyncLoop {

    private final Supplier<Future<Boolean>> step;
    private final Promise<Void> done = Promise.promise();

    private AsyncLoop(Supplier<Future<Boolean>> step) {
        this.step = step;
    }

    /**
     * Runs {@code step} until a round answers {@code false}.
     *
     * @param step one round of the work; its Future answers {@code true} to run another round and
     *             {@code false} when the work is done
     * @return completes after the round that answers {@code false}. It fails with the first failed
     *         round, a step that throws, a step that returns no Future, or a round that answers
     *         neither {@code true} nor {@code false}; no round runs after a failure
     */
    public static Future<Void> repeatWhile(Supplier<Future<Boolean>> step) {
        AsyncLoop loop = new AsyncLoop(Objects.requireNonNull(step, "step"));
        loop.runRounds();
        return loop.done.future();
    }

    /** Runs rounds until one has not completed yet, then continues from its completion. */
    private void runRounds() {
        while (true) {
            Future<Boolean> round;
            try {
                round = Objects.requireNonNull(step.get(), "The loop step returned no Future");
            } catch (RuntimeException thrown) {
                done.tryFail(thrown);
                return;
            }
            if (!round.isComplete()) {
                round.onSuccess(this::continueAfter).onFailure(done::tryFail);
                return;
            }
            if (round.failed()) {
                done.tryFail(round.cause());
                return;
            }
            if (!runAgain(round.result())) {
                return;
            }
        }
    }

    private void continueAfter(Boolean answer) {
        if (runAgain(answer)) {
            runRounds();
        }
    }

    /** Ends the loop on {@code false} or a missing answer; returns whether another round runs. */
    private boolean runAgain(Boolean answer) {
        if (answer == null) {
            done.tryFail(new IllegalStateException("The loop step answered neither true nor false"));
            return false;
        }
        if (!answer) {
            done.tryComplete();
            return false;
        }
        return true;
    }
}
