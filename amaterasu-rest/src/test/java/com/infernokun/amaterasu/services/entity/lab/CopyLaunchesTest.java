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
    void labsTakeTurnsAndLabWorkNeverWaitsBehindPlayerStarts() throws Exception {
        CopyLaunches launches = new CopyLaunches(true, 1, 1, new ServerStarts(10));
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        List<String> order = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(6);
        try {
            // The first start of lab A holds the only player thread
            launches.run("A", null, () -> {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                order.add("A0");
                done.countDown();
            });
            for (int i = 1; i <= 3; i++) {
                String name = "A" + i;
                launches.run("A", null, () -> {
                    order.add(name);
                    done.countDown();
                });
            }
            launches.run("B", null, () -> {
                order.add("B1");
                done.countDown();
            });
            java.util.concurrent.CountDownLatch shared = new java.util.concurrent.CountDownLatch(1);
            launches.submit(() -> {
                order.add("shared");
                shared.countDown();
                done.countDown();
            });
            // Lab work runs at once, though every player thread is busy
            assertThat(shared.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            gate.countDown();
            assertThat(done.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            // Lab B's start takes its turn inside lab A's rush instead of after it
            assertThat(order).containsExactly("shared", "A0", "A1", "B1", "A2", "A3");
        } finally {
            launches.stop();
        }
    }

    @Test
    void startsOnOneServerWaitForAPlaceThere() throws Exception {
        ServerStarts servers = new ServerStarts(2);
        CopyLaunches launches = new CopyLaunches(true, 8, 2, servers);
        AtomicInteger onNode = new AtomicInteger();
        AtomicInteger most = new AtomicInteger();
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(6);
        try {
            for (int i = 0; i < 6; i++) {
                launches.run("lab" + (i % 3), "node", () -> {
                    // A start inside the launch takes no second place
                    servers.around("node", () -> {
                        most.accumulateAndGet(onNode.incrementAndGet(), Math::max);
                        try {
                            Thread.sleep(30);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        onNode.decrementAndGet();
                        return null;
                    });
                    done.countDown();
                });
            }
            assertThat(done.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(most.get()).isEqualTo(2);
            assertThat(servers.running("node")).isZero();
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
