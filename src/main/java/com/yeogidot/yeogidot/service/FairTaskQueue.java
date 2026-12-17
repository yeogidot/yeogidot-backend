package com.yeogidot.yeogidot.service;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;

/**
 * 동시에 실행하는 작업 수를 제한하면서, 대기 중인 소유자끼리 한 작업씩 번갈아 실행한다.
 *
 * <p>먼저 온 순서대로만 처리하면 사진을 많이 올리는 사용자 한 명이 대기열을 차지해, 사진 1장을 올리는 사용자도
 * 그 업로드가 끝날 때까지 기다릴 수 있다. 같은 소유자의 작업은 등록 순서를 지킨다.
 * 대기 중인 작업은 스레드를 쓰지 않는다.</p>
 *
 * <p>작업마다 무게(예: 파일 크기)를 줄 수 있다. 실행 중인 작업의 무게 합이 한도를 넘으면 다음 작업은 자리가 나도
 * 기다린다. 실행 중인 작업이 없으면 한도보다 무거운 작업도 혼자 실행한다. 차례는 바꾸지 않으므로, 맨 앞 작업이
 * 기다리는 동안 뒤의 가벼운 작업도 함께 기다린다.</p>
 */
final class FairTaskQueue {

    private record Task(long weight, Runnable body) {
    }

    private final ExecutorService workers;
    private final long maxWeight;
    // 맨 앞 소유자의 작업 하나를 꺼내고, 작업이 남았으면 맨 뒤로 보낸다.
    private final Map<Object, Queue<Task>> waiting = new LinkedHashMap<>();
    private long runningWeight; // waiting으로 보호한다.

    FairTaskQueue(int maxConcurrent, String threadName) {
        this(maxConcurrent, Long.MAX_VALUE, threadName);
    }

    FairTaskQueue(int maxConcurrent, long maxWeight, String threadName) {
        if (maxConcurrent < 1) throw new IllegalArgumentException("maxConcurrent must be positive");
        if (maxWeight < 1) throw new IllegalArgumentException("maxWeight must be positive");
        this.maxWeight = maxWeight;
        workers = Executors.newFixedThreadPool(maxConcurrent,
                Thread.ofPlatform().name(threadName, 0).daemon(true).factory());
    }

    <T> CompletableFuture<T> submit(Object owner, Supplier<T> task) {
        return submit(owner, 0, task);
    }

    <T> CompletableFuture<T> submit(Object owner, long weight, Supplier<T> task) {
        if (weight < 0) throw new IllegalArgumentException("weight must not be negative");
        CompletableFuture<T> result = new CompletableFuture<>();
        synchronized (waiting) {
            waiting.computeIfAbsent(owner, key -> new ArrayDeque<>()).add(new Task(weight, () -> {
                if (result.isDone()) return; // 차례를 기다리는 동안 취소됐다.
                try {
                    result.complete(task.get());
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            }));
        }
        // 작업 하나를 등록할 때마다 실행 기회도 하나 등록한다. 어떤 작업을 실행할지는 차례가 왔을 때 정한다.
        workers.execute(this::runNext);
        return result;
    }

    private void runNext() {
        Task task = takeNext();
        try {
            task.body().run();
        } finally {
            synchronized (waiting) {
                runningWeight -= task.weight();
                waiting.notifyAll();
            }
        }
    }

    private Task takeNext() {
        synchronized (waiting) {
            // 실행 기회와 작업은 같은 수만큼 등록되므로, 이 스레드가 가져갈 작업은 항상 남아 있다.
            while (runningWeight > 0 && runningWeight + head().weight() > maxWeight) {
                try {
                    waiting.wait();
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt(); // 종료 중이면 기다리지 않고 실행한다.
                    break;
                }
            }
            Iterator<Map.Entry<Object, Queue<Task>>> owners = waiting.entrySet().iterator();
            Map.Entry<Object, Queue<Task>> next = owners.next();
            Object owner = next.getKey();
            Queue<Task> tasks = next.getValue();
            owners.remove();
            Task task = tasks.remove();
            if (!tasks.isEmpty()) {
                waiting.put(owner, tasks);
            }
            runningWeight += task.weight();
            return task;
        }
    }

    private Task head() {
        return waiting.values().iterator().next().peek();
    }
}
