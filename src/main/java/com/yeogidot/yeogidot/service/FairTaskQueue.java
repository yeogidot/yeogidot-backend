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
 */
final class FairTaskQueue {

    private final ExecutorService workers;
    // 맨 앞 소유자의 작업 하나를 꺼내고, 작업이 남았으면 맨 뒤로 보낸다.
    private final Map<Object, Queue<Runnable>> waiting = new LinkedHashMap<>();

    FairTaskQueue(int maxConcurrent, String threadName) {
        workers = Executors.newFixedThreadPool(maxConcurrent,
                Thread.ofPlatform().name(threadName, 0).daemon(true).factory());
    }

    <T> CompletableFuture<T> submit(Object owner, Supplier<T> task) {
        CompletableFuture<T> result = new CompletableFuture<>();
        synchronized (waiting) {
            waiting.computeIfAbsent(owner, key -> new ArrayDeque<>()).add(() -> {
                if (result.isDone()) return; // 차례를 기다리는 동안 취소됐다.
                try {
                    result.complete(task.get());
                } catch (Throwable failure) {
                    result.completeExceptionally(failure);
                }
            });
        }
        // 작업 하나를 등록할 때마다 실행 기회도 하나 등록한다. 어떤 작업을 실행할지는 차례가 왔을 때 정한다.
        workers.execute(() -> takeNext().run());
        return result;
    }

    private Runnable takeNext() {
        synchronized (waiting) {
            Iterator<Map.Entry<Object, Queue<Runnable>>> owners = waiting.entrySet().iterator();
            Map.Entry<Object, Queue<Runnable>> next = owners.next();
            Object owner = next.getKey();
            Queue<Runnable> tasks = next.getValue();
            owners.remove();
            Runnable task = tasks.remove();
            if (!tasks.isEmpty()) {
                waiting.put(owner, tasks);
            }
            return task;
        }
    }
}
