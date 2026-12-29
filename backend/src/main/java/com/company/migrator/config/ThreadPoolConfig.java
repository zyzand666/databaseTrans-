package com.company.migrator.config;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ThreadPoolConfig {

    @Bean(name = "etlJobExecutor", destroyMethod = "shutdown")
    public ExecutorService etlJobExecutor(MigratorProperties props) {
        int maxJobs = Math.max(2, props.getMaxConcurrentJobs());
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                maxJobs, maxJobs * 2,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(256),
                namedFactory("etl-batch-"));
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    @Bean(name = "etlTaskExecutor", destroyMethod = "shutdown")
    public ExecutorService etlTaskExecutor(MigratorProperties props) {
        int maxJobs = Math.max(2, props.getMaxConcurrentJobs());
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                maxJobs, maxJobs * 2,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(2048),
                namedFactory("etl-task-"));
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    /**
     * 分片执行线程池：BatchOrchestrator 会在提交前先通过任务级/批次级/JVM 全局并发闸门获取许可，
     * 避免阻塞任务占满核心线程引发队头饥饿，并防止多批次并发击穿数据源连接池上限。
     */
    @Bean(name = "etlShardExecutor", destroyMethod = "shutdown")
    public ExecutorService etlShardExecutor(MigratorProperties props) {
        int maxShards = Math.max(4, props.getMaxConcurrentShards());
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                maxShards, maxShards * 2,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(1024),
                namedFactory("etl-shard-"));
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    @Bean(name = "etlReaderExecutor", destroyMethod = "shutdown")
    public ExecutorService etlReaderExecutor(MigratorProperties props) {
        int maxShards = Math.max(4, props.getMaxConcurrentShards());
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                maxShards, maxShards * 2,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(1024),
                namedFactory("etl-reader-"));
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    @Bean(name = "etlWriterExecutor", destroyMethod = "shutdown")
    public ExecutorService etlWriterExecutor(MigratorProperties props) {
        int maxShards = Math.max(4, props.getMaxConcurrentShards());
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                maxShards, maxShards * 2,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(1024),
                namedFactory("etl-writer-"));
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    /**
     * 共享有界辅助异步线程池：供元数据探测、核验并发、DDL 并发及预导入子进程使用，避免每次请求新建/泄漏线程池。
     */
    @Bean(name = "controlPlaneIoExecutor", destroyMethod = "shutdown")
    public ExecutorService controlPlaneIoExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                16, 16,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(512),
                namedFactory("cp-io-"),
                new ThreadPoolExecutor.CallerRunsPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    /**
     * 4000万级异步全量逐行全字段精校专用有界线程池（守护线程），与迁移主链路隔离。
     */
    @Bean(name = "fullRowVerifyExecutor", destroyMethod = "shutdown")
    public ExecutorService fullRowVerifyExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                16, 16,
                60L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(256),
                namedFactory("full-verify-"));
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    /**
     * 共享轻量级 SSE 调度线程池（守护线程）。
     */
    @Bean(name = "controlPlaneScheduler", destroyMethod = "shutdown")
    public ScheduledExecutorService controlPlaneScheduler() {
        return Executors.newScheduledThreadPool(4, namedFactory("cp-sched-"));
    }

    private ThreadFactory namedFactory(final String prefix) {
        final AtomicInteger idx = new AtomicInteger(1);
        return new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + idx.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        };
    }
}
