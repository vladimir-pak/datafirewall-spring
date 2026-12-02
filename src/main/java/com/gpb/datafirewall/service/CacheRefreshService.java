package com.gpb.datafirewall.service;

import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import com.gpb.datafirewall.dto.RefreshResult;
import com.gpb.datafirewall.properties.SyncProperties;
import com.gpb.datafirewall.service.impl.DqChecksCacheRefreshServiceImpl;
import com.gpb.datafirewall.service.impl.PoliticsCacheRefreshServiceImpl;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.*;

@Service
@Slf4j
public class CacheRefreshService {

    private final DqChecksCacheRefreshServiceImpl dqChecksRefreshService;
    private final PoliticsCacheRefreshServiceImpl politicsCacheRefreshServiceImpl;
    private final SyncProperties syncProperties;

    private final Executor cacheRefreshExecutor;
    private final Executor compilationCheckExecutor;

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean scheduledEnabled = new AtomicBoolean(true);

    public CacheRefreshService(DqChecksCacheRefreshServiceImpl dqChecksRefreshService,
                               PoliticsCacheRefreshServiceImpl politicsCacheRefreshServiceImpl,
                               SyncProperties syncProperties,
                               @Qualifier("cacheRefreshExecutor") Executor cacheRefreshExecutor,
                               @Qualifier("compilationCheckExecutor") Executor compilationCheckExecutor) {
        this.dqChecksRefreshService = dqChecksRefreshService;
        this.politicsCacheRefreshServiceImpl = politicsCacheRefreshServiceImpl;
        this.syncProperties = syncProperties;
        this.cacheRefreshExecutor = cacheRefreshExecutor;
        this.compilationCheckExecutor = compilationCheckExecutor;
    }

    @PostConstruct
    public void init() {
        scheduledEnabled.set(syncProperties.isEnabled());
    }

    @Scheduled(fixedDelayString = "${sync.interval:60000}")
    public void refreshCacheScheduled() {
        if (!scheduledEnabled.get()) {
            log.debug("Автоматическое обновление кэша отключено");
            return;
        }

        RefreshResult result = runRefresh("scheduler");

        if (!result.started()) {
            log.debug("Плановый запуск пропущен: обновление уже выполняется");
        }
    }

    public RefreshResult refreshCacheNow() {
        return runRefresh("manual");
    }

    public RefreshResult checkCompilation(String databaseSchema) {
        long startedAt = System.nanoTime();
        long timeoutMs = syncProperties.getTimeoutMs();
        FutureTask<Map<Integer, String>> task = new FutureTask<>(() -> dqChecksRefreshService.compileAll(databaseSchema));
        try {
            compilationCheckExecutor.execute(task);
        } catch (RejectedExecutionException e) {
            log.warn("Запуск проверки компиляции отклонён: schema={}", databaseSchema, e);
            return RefreshResult.running();
        }

        try {
            Map<Integer, String> errors = task.get(timeoutMs, TimeUnit.MILLISECONDS);
            long durationMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            if (!errors.isEmpty()) {
                return RefreshResult.partialSuccess(durationMs, "Проверка компиляции завершена с ошибками. Rule: "
                        + new TreeSet<>(errors.keySet()));
            }
            return RefreshResult.success(durationMs);
        } catch (TimeoutException e) {
            task.cancel(true);
            log.error("Превышен timeout проверки компиляции: schema={}, timeoutMs={}", databaseSchema, timeoutMs, e);
            return RefreshResult.timeout(timeoutMs);
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            return RefreshResult.failed("Compilation check interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            log.error("Ошибка проверки компиляции: schema={}", databaseSchema, cause);
            return RefreshResult.failed(cause.getMessage());
        }
    }

    public void enableScheduledRefresh() {
        scheduledEnabled.set(true);
        log.info("Обновление кэша по расписанию включено");
    }

    public void disableScheduledRefresh() {
        scheduledEnabled.set(false);
        log.info("Обновление кэша по расписанию выключено");
    }

    public boolean isScheduledRefreshEnabled() {
        return scheduledEnabled.get();
    }

    private RefreshResult runRefresh(String trigger) {
        if (!running.compareAndSet(false, true)) {
            return RefreshResult.running();
        }

        long startedAt = System.currentTimeMillis();
        long timeoutMs = syncProperties.getTimeoutMs();

        CompletableFuture<Void> f1 = null;
        CompletableFuture<Void> f2 = null;

        try {
            log.info("=== Запуск обновления кэша. trigger={} timeoutMs={} ===", trigger, timeoutMs);

            f1 = CompletableFuture.runAsync(
                    dqChecksRefreshService::refreshCaches,
                    cacheRefreshExecutor
            );

            f2 = CompletableFuture.runAsync(
                    politicsCacheRefreshServiceImpl::refreshCaches,
                    cacheRefreshExecutor
            );

            CompletableFuture.allOf(f1, f2).get(timeoutMs, TimeUnit.MILLISECONDS);

            long durationMs = System.currentTimeMillis() - startedAt;
            var compilationErrors = dqChecksRefreshService.getLastCompilationErrors();

            if (!compilationErrors.isEmpty()) {
                log.warn(
                        "=== Обновление кэша завершено частично. trigger={} durationMs={} "
                                + "skippedRules={} errors={} ===",
                        trigger,
                        durationMs,
                        compilationErrors.keySet(),
                        compilationErrors
                );
                return RefreshResult.partialSuccess(durationMs, compilationErrors.keySet());
            }

            log.info("=== Обновление кэша завершено успешно. trigger={} durationMs={} ===", trigger, durationMs);
            return RefreshResult.success(durationMs);

        } catch (TimeoutException e) {
            log.error("Превышен timeout обновления кэша. trigger={} timeoutMs={}", trigger, timeoutMs, e);

            cancelFuture("dqChecks", f1);
            cancelFuture("politics", f2);

            return RefreshResult.timeout(timeoutMs);

        } catch (ExecutionException e) {
            log.error("Ошибка в асинхронной задаче обновления кэша. trigger={}", trigger, e.getCause());

            cancelFuture("dqChecks", f1);
            cancelFuture("politics", f2);

            return RefreshResult.failed(e.getCause() != null ? e.getCause().getMessage() : e.getMessage());

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("Поток обновления кэша был прерван. trigger={}", trigger, e);

            cancelFuture("dqChecks", f1);
            cancelFuture("politics", f2);

            return RefreshResult.failed("Refresh interrupted");
        } catch (Exception e) {
            log.error("Ошибка при обновлении кэша. trigger={}", trigger, e);

            cancelFuture("dqChecks", f1);
            cancelFuture("politics", f2);

            return RefreshResult.failed(e.getMessage());
        } finally {
            running.set(false);
        }
    }

    private void cancelFuture(String name, CompletableFuture<Void> future) {
        if (future != null && !future.isDone()) {
            boolean cancelled = future.cancel(true);
            log.warn("Задача {} отменена: {}", name, cancelled);
        }
    }
}
