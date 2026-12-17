package com.yeogidot.yeogidot.service;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FairTaskQueueTest {

    @Test
    void 작업이_많은_소유자가_먼저_와도_나중에_온_소유자와_번갈아_실행한다() throws Exception {
        FairTaskQueue queue = new FairTaskQueue(1, "fair-order-");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        List<CompletableFuture<?>> all = new ArrayList<>();

        all.add(queue.submit("큰 업로드", () -> { started.countDown(); await(release); return order.add("큰1"); }));
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        for (int i = 2; i <= 4; i++) {
            String name = "큰" + i;
            all.add(queue.submit("큰 업로드", () -> order.add(name)));
        }
        all.add(queue.submit("다른 사용자", () -> order.add("작은1")));
        all.add(queue.submit("다른 사용자", () -> order.add("작은2")));
        release.countDown();
        CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(5, TimeUnit.SECONDS);

        assertThat(order).containsExactly("큰1", "큰2", "작은1", "큰3", "작은2", "큰4");
    }

    @Test
    void 소유자가_많아도_동시_실행_수는_한도를_넘지_않고_모든_작업을_실행한다() throws Exception {
        FairTaskQueue queue = new FairTaskQueue(3, "fair-limit-");
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        CountDownLatch three = new CountDownLatch(3);
        List<CompletableFuture<Integer>> all = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            int number = i;
            all.add(queue.submit(i % 7, () -> {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                three.countDown();
                await(three);
                active.decrementAndGet();
                return number;
            }));
        }
        CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);

        assertThat(peak.get()).isEqualTo(3);
        assertThat(all).extracting(CompletableFuture::join).doesNotHaveDuplicates().hasSize(60);
    }

    @Test
    void 작업이_실패해도_다음_작업을_계속_실행한다() {
        FairTaskQueue queue = new FairTaskQueue(1, "fair-failure-");
        CompletableFuture<Object> failed = queue.submit("a", () -> { throw new IllegalStateException("실패"); });

        assertThatThrownBy(failed::join).isInstanceOf(CompletionException.class).hasCauseInstanceOf(IllegalStateException.class);
        assertThat(queue.submit("a", () -> "완료").orTimeout(5, TimeUnit.SECONDS).join()).isEqualTo("완료");
    }

    @Test
    void 차례를_기다리다_취소된_작업은_실행하지_않는다() throws Exception {
        FairTaskQueue queue = new FairTaskQueue(1, "fair-cancel-");
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger executed = new AtomicInteger();
        queue.submit("a", () -> { await(release); return null; });
        CompletableFuture<Integer> cancelled = queue.submit("a", executed::incrementAndGet);
        cancelled.cancel(false);
        release.countDown();

        assertThat(queue.submit("a", () -> "완료").get(5, TimeUnit.SECONDS)).isEqualTo("완료");
        assertThat(executed.get()).isZero();
    }

    @Test
    void 실행_중인_무게_합이_한도를_넘지_않게_기다린다() throws Exception {
        FairTaskQueue queue = new FairTaskQueue(3, 10, "fair-weight-");
        AtomicInteger active = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        List<CompletableFuture<Integer>> all = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            all.add(queue.submit(i % 3, 6, () -> {
                peak.accumulateAndGet(active.incrementAndGet(), Math::max);
                sleep(20);
                return active.decrementAndGet();
            }));
        }
        CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);

        assertThat(peak.get()).isEqualTo(1); // 6 + 6 > 10
    }

    @Test
    void 무게_합이_한도_안이면_자리_수만큼_함께_실행한다() throws Exception {
        FairTaskQueue queue = new FairTaskQueue(3, 10, "fair-light-");
        CountDownLatch three = new CountDownLatch(3);
        List<CompletableFuture<Boolean>> all = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            all.add(queue.submit(i, 3, () -> { three.countDown(); await(three); return true; }));
        }

        assertThat(CompletableFuture.allOf(all.toArray(CompletableFuture[]::new))
                .thenApply(ignored -> true).get(5, TimeUnit.SECONDS)).isTrue();
    }

    @Test
    void 한도보다_무거운_작업도_혼자_실행한다() throws Exception {
        FairTaskQueue queue = new FairTaskQueue(3, 10, "fair-heavy-");

        assertThat(queue.submit("a", 50, () -> "완료").get(5, TimeUnit.SECONDS)).isEqualTo("완료");
        assertThat(queue.submit("a", 5, () -> "다음").get(5, TimeUnit.SECONDS)).isEqualTo("다음");
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("대기 시간 초과");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }
}
