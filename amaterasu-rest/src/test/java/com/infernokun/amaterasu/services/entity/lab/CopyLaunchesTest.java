package com.infernokun.amaterasu.services.entity.lab;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class CopyLaunchesTest {
    @Test
    void aBatchRunsEveryItemAtMostSoManyAtOnce() {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        Set<Integer> done = ConcurrentHashMap.newKeySet();
        List<Integer> items = IntStream.range(0, 13).boxed().toList();

        CopyLaunches.batch(items, 3, item -> {
            most.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            inFlight.decrementAndGet();
            done.add(item);
        });

        assertThat(done).hasSize(13);
        assertThat(most.get()).isEqualTo(3);
    }

    @Test
    void startsBeyondTheLimitWaitTheirTurn() throws Exception {
        CopyLaunches launches = new CopyLaunches(true, 2);
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(7);
        try {
            for (int i = 0; i < 7; i++) {
                launches.run(() -> {
                    most.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    inFlight.decrementAndGet();
                    done.countDown();
                });
            }
            assertThat(done.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(most.get()).isEqualTo(2);
        } finally {
            launches.stop();
        }
    }

    @Test
    void oneFailingItemDoesNotStopTheRest() {
        Set<Integer> done = ConcurrentHashMap.newKeySet();
        CopyLaunches.batch(List.of(1, 2, 3, 4), 2, item -> {
            if (item == 2) {
                throw new IllegalStateException("no room");
            }
            done.add(item);
        });
        assertThat(done).containsExactlyInAnyOrder(1, 3, 4);
    }
}
