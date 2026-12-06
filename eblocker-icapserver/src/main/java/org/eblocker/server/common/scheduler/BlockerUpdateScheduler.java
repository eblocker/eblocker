/*
 * Copyright 2020 eBlocker Open Source UG (haftungsbeschraenkt)
 *
 * Licensed under the EUPL, Version 1.2 or - as soon they will be
 * approved by the European Commission - subsequent versions of the EUPL
 * (the "License"); You may not use this work except in compliance with
 * the License. You may obtain a copy of the License at:
 *
 *   https://joinup.ec.europa.eu/page/eupl-text-11-12
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" basis,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
 * implied. See the License for the specific language governing
 * permissions and limitations under the License.
 */
package org.eblocker.server.common.scheduler;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import org.eblocker.server.common.blocker.BlockerService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

@Singleton
public class BlockerUpdateScheduler extends FixedRateScheduler {

    private static final Logger log = LoggerFactory.getLogger(BlockerUpdateScheduler.class);
    public static final String FORCE_UPDATE_TRIGGER_FILE = "/run/eblocker-force-blocker-update";
    public static final String LOCAL_TRIGGER_FILENAME = ".force-update";

    private final BlockerService blockerService;
    private final Path localStoragePath;
    private final ScheduledExecutorService fallbackExecutor;
    private volatile ScheduledExecutorService scheduledExecutor;
    private final AtomicBoolean updateRunning = new AtomicBoolean(false);

    public BlockerUpdateScheduler(BlockerService blockerService,
                                  long startupDelay,
                                  long fixedRate) {
        this(blockerService, startupDelay, fixedRate, null, null);
    }

    @Inject
    public BlockerUpdateScheduler(BlockerService blockerService,
                                  @Named("executor.custom.blocker.update.startupDelay") long startupDelay,
                                  @Named("executor.custom.blocker.update.fixedRate") long fixedRate,
                                  @Named("blocker.localStorage.path") String localStoragePath,
                                  @Named("lowPrioScheduledExecutor") ScheduledExecutorService executorService) {
        super(blockerService::update, startupDelay, fixedRate);
        this.blockerService = blockerService;
        this.localStoragePath = (localStoragePath != null && !localStoragePath.isEmpty())
                ? Paths.get(localStoragePath) : null;
        this.fallbackExecutor = executorService;
    }

    @Override
    public void schedule(ScheduledExecutorService service) {
        this.scheduledExecutor = service;
        super.schedule(service);

        // Auto-expand any custom pattern list that still has unexpanded !#include directives on boot
        service.schedule(this::checkBootUnexpandedIncludes, 15, TimeUnit.SECONDS);

        // Lightweight watcher for CLI-triggered immediate updates (e.g. ./apply.sh update-lists)
        service.scheduleWithFixedDelay(this::pollTriggerFile, 5, 5, TimeUnit.SECONDS);
    }

    /**
     * Triggers an immediate asynchronous update of all custom filter lists.
     *
     * @return {@code true} if an update run was queued, {@code false} if one is already running
     */
    public boolean triggerUpdateAsync() {
        ScheduledExecutorService exec = fallbackExecutor != null ? fallbackExecutor : scheduledExecutor;
        if (exec == null) {
            runGuardedUpdate("immediate");
            return true;
        }
        if (!updateRunning.compareAndSet(false, true)) {
            log.info("Custom filter list update already in progress; skipping duplicate trigger");
            return false;
        }
        exec.submit(() -> {
            try {
                log.info("Starting immediate update of custom filter lists...");
                blockerService.update();
            } catch (Exception e) {
                log.error("Immediate custom filter list update failed", e);
            } finally {
                updateRunning.set(false);
            }
        });
        return true;
    }

    private void runGuardedUpdate(String reason) {
        if (!updateRunning.compareAndSet(false, true)) {
            return;
        }
        try {
            log.info("Starting {} update of custom filter lists...", reason);
            blockerService.update();
        } catch (Exception e) {
            log.error("Custom filter list update ({}) failed", reason, e);
        } finally {
            updateRunning.set(false);
        }
    }

    private void checkBootUnexpandedIncludes() {
        if (localStoragePath == null || !Files.isDirectory(localStoragePath)) {
            return;
        }
        try (Stream<Path> files = Files.list(localStoragePath)) {
            boolean needsExpand = files
                    .filter(Files::isRegularFile)
                    .anyMatch(BlockerUpdateScheduler::hasUnexpandedInclude);
            if (needsExpand) {
                log.info("Detected unexpanded !#include directive in custom filter list under {}; triggering immediate update", localStoragePath);
                triggerUpdateAsync();
            }
        } catch (IOException e) {
            log.debug("Could not scan {} for unexpanded !#include directives", localStoragePath, e);
        }
    }

    private void pollTriggerFile() {
        boolean triggered = consumeTriggerFile(Paths.get(FORCE_UPDATE_TRIGGER_FILE));
        if (!triggered && localStoragePath != null) {
            triggered = consumeTriggerFile(localStoragePath.resolve(LOCAL_TRIGGER_FILENAME));
        }
        if (triggered) {
            log.info("Force custom filter list update trigger detected");
            triggerUpdateAsync();
        }
    }

    private static boolean consumeTriggerFile(Path trigger) {
        try {
            return Files.deleteIfExists(trigger);
        } catch (IOException e) {
            return false;
        }
    }

    static boolean hasUnexpandedInclude(Path file) {
        if (!Files.isRegularFile(file)) {
            return false;
        }
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.startsWith("!#include ") || line.startsWith("!#include\t")) {
                    return true;
                }
            }
        } catch (IOException ignored) {
            return false;
        }
        return false;
    }
}
