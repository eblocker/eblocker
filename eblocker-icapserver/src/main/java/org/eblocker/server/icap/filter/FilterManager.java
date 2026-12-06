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
package org.eblocker.server.icap.filter;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.inject.Inject;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import org.eblocker.crypto.CryptoException;
import org.eblocker.crypto.CryptoService;
import org.eblocker.crypto.CryptoServiceFactory;
import org.eblocker.crypto.json.JSONCryptoHandler;
import org.eblocker.crypto.keys.KeyWrapper;
import org.eblocker.server.common.data.DataSource;
import org.eblocker.server.common.data.systemstatus.SubSystem;
import org.eblocker.server.common.exceptions.EblockerException;
import org.eblocker.server.common.startup.SubSystemInit;
import org.eblocker.server.common.startup.SubSystemService;
import org.eblocker.server.icap.filter.csv.CSVLineParser;
import org.eblocker.server.icap.filter.easylist.EasyListLineParser;
import org.eblocker.server.icap.filter.learning.AsynchronousLearningFilter;
import org.eblocker.server.icap.filter.learning.NotLearningFilter;
import org.eblocker.server.icap.filter.learning.SynchronousLearningFilter;
import org.eblocker.server.icap.filter.url.UrlFilter;
import org.eblocker.server.icap.filter.url.UrlLineParser;
import org.eblocker.server.icap.resources.EblockerResource;
import org.eblocker.server.icap.resources.ResourceHandler;
import org.eblocker.server.icap.resources.SimpleResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Singleton
@SubSystemService(SubSystem.ICAP_SERVER)
public class FilterManager {
    private static final Logger log = LoggerFactory.getLogger(FilterManager.class);

    private static final Filter NULL_FILTER = new NullFilter(FilterPriority.LOWEST);

    private final String defaultFilterStoreConfigurations;
    private final Path cacheDirectory;
    private final String fileSuffix;
    private final DataSource dataSource;
    private final ObjectMapper objectMapper;
    private final KeyWrapper systemKey;
    private final Path tmpDir;

    private List<FilterStoreConfiguration> configurations;
    private volatile Cache cache; //NOSONAR: copy-on-write

    @Inject
    public FilterManager(@Named("filterStore.default.config") String defaultFilterStoreConfigurations,
                         @Named("filterStore.cache.directory") String cacheDirectory,
                         @Named("filterStore.cache.file.suffix") String fileSuffix,
                         DataSource dataSource,
                         ObjectMapper objectMapper,
                         @Named("systemKey") KeyWrapper systemKey,
                         @Named("tmpDir") String tmpDir) {
        this.defaultFilterStoreConfigurations = defaultFilterStoreConfigurations;
        this.cacheDirectory = Paths.get(cacheDirectory);
        this.fileSuffix = fileSuffix;
        this.dataSource = dataSource;
        this.objectMapper = objectMapper;
        this.systemKey = systemKey;
        this.tmpDir = Paths.get(tmpDir);
    }

    @SubSystemInit
    public void init() {
        configurations = dataSource.getAll(FilterStoreConfiguration.class);
        checkAndApplyDefaultConfigurationUpdates();
        load();
    }

    public Filter getFilter(Category category) {
        if (cache == null) {
            return NULL_FILTER;
        }
        return cache.filterByCategory.getOrDefault(category, NULL_FILTER);
    }

    public org.eblocker.server.icap.filter.url.QueryParamFilterIndex getQueryParamFilterIndex() {
        if (cache == null || cache.queryParamFilterIndex == null) {
            return org.eblocker.server.icap.filter.url.QueryParamFilterIndex.EMPTY;
        }
        return cache.queryParamFilterIndex;
    }

    public FilterStore getFilterStore(int id) {
        if (cache == null) {
            return null;
        }
        return cache.storeById.get(id);
    }

    public List<FilterStoreConfiguration> getFilterConfigurations() {
        return configurations;
    }

    public FilterStoreConfiguration getFilterStoreConfigurationById(int id) {
        return configurations.stream()
                .filter(c -> id == c.getId())
                .findAny()
                .orElse(null);
    }

    public synchronized FilterStoreConfiguration addFilter(FilterStoreConfiguration configuration) {
        int id = dataSource.nextId(FilterStoreConfiguration.class);
        FilterStoreConfiguration addedConfiguration = new FilterStoreConfiguration(id,
                configuration.getName(),
                configuration.getCategory(),
                false,
                configuration.getVersion(),
                configuration.getResources(),
                configuration.getLearningMode(),
                configuration.getFormat(),
                configuration.isLearnForAllDomains(),
                configuration.getRuleFilters(),
                configuration.isEnabled());

        List<FilterStoreConfiguration> newConfigurations = new ArrayList<>(configurations);
        newConfigurations.add(addedConfiguration);
        Map<Integer, FilterStore> storeById = new HashMap<>(cache.storeById);
        if (addedConfiguration.isEnabled()) {
            if (isIndexedPatternCategory(addedConfiguration.getCategory())) {
                // Persist a lightweight metadata marker (not a multi-MB rule dump) for cache compatibility
                FilterStore marker = new FilterStore(new NotLearningFilter(), true);
                marker.markUpdated();
                save(marker, addedConfiguration);
            } else {
                FilterStore store = createFilterStore(addedConfiguration);
                storeById.put(addedConfiguration.getId(), store);
            }
        }
        updateCache(newConfigurations, c -> storeById.get(c.getId()), true);

        // make new filter visible (and permanent)
        configurations = newConfigurations;
        dataSource.save(addedConfiguration, addedConfiguration.getId());
        return addedConfiguration;
    }

    /**
     * Updates a filter configuration.
     * <p>
     * !! ONLY SUPPORTS ENABLE/DISABLE CURRENTLY !!
     */
    public synchronized FilterStoreConfiguration updateFilter(FilterStoreConfiguration configuration) {
        int index = indexOfConfiguration(configuration.getId());
        if (index == -1) {
            return null;
        }

        List<FilterStoreConfiguration> updatedConfigurations = new ArrayList<>(configurations);
        FilterStoreConfiguration storedConfiguration = updatedConfigurations.get(index);
        FilterStoreConfiguration updatedConfiguration = new FilterStoreConfiguration(
                storedConfiguration.getId(),
                storedConfiguration.getName(),
                storedConfiguration.getCategory(),
                storedConfiguration.isBuiltin(),
                storedConfiguration.getVersion(),
                storedConfiguration.getResources(),
                storedConfiguration.getLearningMode(),
                storedConfiguration.getFormat(),
                storedConfiguration.isLearnForAllDomains(),
                storedConfiguration.getRuleFilters(),
                configuration.isEnabled());
        updatedConfigurations.set(index, updatedConfiguration);
        boolean enabling = !storedConfiguration.isEnabled() && updatedConfiguration.isEnabled();
        updateCache(updatedConfigurations, c -> {
            FilterStore existing = cache != null ? cache.storeById.get(c.getId()) : null;
            if (existing != null) {
                return existing;
            }
            FilterStore loaded = loadOrCreate(c);
            update(loaded, c);
            return loaded;
        }, enabling);

        // make update configuration visible
        configurations = updatedConfigurations;
        dataSource.save(updatedConfiguration, updatedConfiguration.getId());
        return updatedConfiguration;
    }

    public synchronized void removeFilter(int id) {
        int i = indexOfConfiguration(id);
        if (i == -1) {
            return;
        }

        FilterStoreConfiguration configuration = configurations.get(i);
        if (configuration.isBuiltin()) {
            throw new IllegalArgumentException("can not delete builtin filter");
        }

        List<FilterStoreConfiguration> newConfigurations = new ArrayList<>(configurations);
        newConfigurations.remove(i);
        updateCache(newConfigurations, c -> cache.storeById.get(c.getId()), false);

        // make update visible
        configurations = newConfigurations;
        dataSource.delete(FilterStoreConfiguration.class, id);
    }

    private int indexOfConfiguration(int id) {
        for (int i = 0; i < configurations.size(); ++i) {
            if (configurations.get(i).getId() == id) {
                return i;
            }
        }
        return -1;
    }

    private synchronized void load() {
        updateCache(configurations, this::loadOrCreate, false);
    }

    private synchronized void updateCache(List<FilterStoreConfiguration> configurations,
                                          Function<FilterStoreConfiguration, FilterStore> nonIndexedStoreLoader,
                                          boolean failFastOnLowMemory) {
        Cache newCache = new Cache();
        Map<Category, List<FilterStore>> nonIndexedStoresByCategory = new EnumMap<>(Category.class);
        org.eblocker.server.icap.filter.url.NetworkFilterIndex.StreamingSession streamingSession = null;

        List<FilterStoreConfiguration> orderedConfigs = new ArrayList<>(configurations);
        orderedConfigs.sort((a, b) -> {
            if (a.isBuiltin() != b.isBuiltin()) {
                return a.isBuiltin() ? -1 : 1;
            }
            return Integer.compare(a.getId() != null ? a.getId() : Integer.MAX_VALUE,
                    b.getId() != null ? b.getId() : Integer.MAX_VALUE);
        });

        for (FilterStoreConfiguration configuration : orderedConfigs) {
            if (!configuration.isEnabled()) {
                continue;
            }
            Category category = configuration.getCategory();
            if (isIndexedPatternCategory(category)) {
                if (streamingSession == null) {
                    streamingSession = new org.eblocker.server.icap.filter.url.NetworkFilterIndex.StreamingSession();
                }
                if (streamingSession.getTotalAccepted() > 0 && !hasSafeMemoryHeadroom()) {
                    String msg = "Insufficient JVM memory headroom to load filter list '"
                            + configuration.getName() + "' (id=" + configuration.getId() + ")";
                    if (failFastOnLowMemory) {
                        log.error("{}; rejecting change to prevent OutOfMemoryError", msg);
                        throw new IllegalStateException(msg);
                    }
                    log.error("{}; skipping remaining pattern lists to keep icapserver stable", msg);
                    continue;
                }
                streamingSession.ensureCategory(category);
                newCache.sourceNameById.put(configuration.getId(), configuration.getName());
                FilterStore metaStore = new FilterStore(new NotLearningFilter(), true);
                streamIndexedConfiguration(configuration, streamingSession, metaStore);
                newCache.storeById.put(configuration.getId(), metaStore);
            } else {
                FilterStore filterStore = nonIndexedStoreLoader.apply(configuration);
                if (filterStore == null) {
                    continue;
                }
                newCache.storeById.put(configuration.getId(), filterStore);
                nonIndexedStoresByCategory.computeIfAbsent(category, k -> new ArrayList<>()).add(filterStore);
            }
        }

        if (streamingSession != null) {
            org.eblocker.server.icap.filter.url.NetworkFilterIndex.StreamingResult result = streamingSession.finish();
            newCache.filterByCategory.putAll(result.getIndexesByCategory());
            newCache.queryParamFilterIndex = result.getQueryParamFilterIndex();
        }

        for (Map.Entry<Category, List<FilterStore>> e : nonIndexedStoresByCategory.entrySet()) {
            Category category = e.getKey();
            List<FilterStore> stores = e.getValue();
            if (stores.size() > 1) {
                List<Filter> filters = stores.stream().map(FilterStore::getFilter).collect(Collectors.toList());
                newCache.filterByCategory.put(category, new FilterList(filters));
            } else {
                newCache.filterByCategory.put(category, stores.get(0).getFilter());
            }
        }

        // make loaded filter stores atomically available to update threads
        this.cache = newCache;
    }

    private boolean hasSafeMemoryHeadroom() {
        Runtime rt = Runtime.getRuntime();
        long maxMem = rt.maxMemory();
        if (maxMem == Long.MAX_VALUE) {
            return true;
        }
        long minFree = Math.max(48L * 1024 * 1024, maxMem / 8);
        long avail = maxMem - (rt.totalMemory() - rt.freeMemory());
        if (avail >= minFree) {
            return true;
        }
        System.gc();
        avail = maxMem - (rt.totalMemory() - rt.freeMemory());
        return avail >= minFree;
    }

    private void streamIndexedConfiguration(FilterStoreConfiguration configuration,
                                            org.eblocker.server.icap.filter.url.NetworkFilterIndex.StreamingSession session,
                                            FilterStore metaStore) {
        List<EblockerResource> existingResources = filterResources(configuration.getResources());
        if (existingResources.isEmpty()) {
            log.info("No resources available to load filter {}", configuration.getId());
            return;
        }
        try {
            long start = System.currentTimeMillis();
            FilterParser parser = getParser(configuration.getFormat());
            Predicate<Filter> predicate = buildRulePredicate(configuration.getRuleFilters());
            Category category = configuration.getCategory();
            int sourceId = configuration.getId() != null ? configuration.getId() : -1;
            for (EblockerResource resource : existingResources) {
                try (InputStream inputStream = ResourceHandler.getInputStream(resource)) {
                    parser.parse(inputStream, filter -> {
                        if (predicate.test(filter)) {
                            session.accept(category, filter, sourceId);
                        }
                    });
                }
            }
            metaStore.markUpdated();
            log.debug("streamed indexed filter {} ({}) in {}ms", configuration.getId(), configuration.getName(),
                    System.currentTimeMillis() - start);
        } catch (IOException e) {
            log.error("failed to stream indexed filter {}", configuration.getId(), e);
        }
    }

    private static boolean isIndexedPatternCategory(Category category) {
        return category == Category.ADS
                || category == Category.TRACKER_BLOCKER
                || category == Category.MALWARE;
    }

    public synchronized void update() {
        boolean anyUpdated = false;
        for (FilterStoreConfiguration configuration : configurations) {
            if (!configuration.isEnabled()) {
                continue;
            }
            FilterStore filterStore = cache.storeById.get(configuration.getId());
            if (filterStore == null) {
                continue;
            }
            try {
                if (isIndexedPatternCategory(configuration.getCategory())) {
                    List<EblockerResource> existingResources = filterResources(configuration.getResources());
                    if (!existingResources.isEmpty() && updateNecessary(filterStore.getLastUpdate(), existingResources)) {
                        anyUpdated = true;
                    }
                } else {
                    Date before = filterStore.getLastUpdate();
                    update(filterStore, configuration);
                    Date after = filterStore.getLastUpdate();
                    if (after != null && !after.equals(before)) {
                        anyUpdated = true;
                    }
                }
            } catch (Exception e) {
                log.error("Cannot update current filter configuration: {} ({})", configuration.getId(), configuration.getName(), e);
            }
        }
        if (anyUpdated) {
            updateCache(configurations, c -> cache.storeById.get(c.getId()), false);
        }
    }

    private synchronized void save() {
        for (FilterStoreConfiguration configuration : configurations) {
            if (!configuration.isEnabled() || isIndexedPatternCategory(configuration.getCategory())) {
                continue;
            }
            FilterStore filterStore = cache.storeById.get(configuration.getId());
            if (filterStore == null) {
                continue;
            }
            try {
                save(filterStore, configuration);
            } catch (Exception e) {
                log.error("Cannot save current filter configuration: {} ({})", configuration.getId(), configuration.getName(), e);
            }
        }
    }

    private void checkAndApplyDefaultConfigurationUpdates() {
        Map<Integer, FilterStoreConfiguration> defaultConfigurationsById = loadDefaultConfigurations();

        for (ListIterator<FilterStoreConfiguration> i = configurations.listIterator(); i.hasNext(); ) {
            FilterStoreConfiguration configuration = i.next();
            if (configuration.isBuiltin()) {
                int id = configuration.getId();
                FilterStoreConfiguration defaultConfiguration = defaultConfigurationsById.remove(id);
                if (defaultConfiguration == null) {
                    log.debug("removing obsolete configuration id: {} key: {} name: {}", id, configuration.getId(), configuration.getName());
                    dataSource.delete(FilterStoreConfiguration.class, id);
                    i.remove();
                    deleteCachedStore(configuration);
                } else if (configuration.getVersion() < defaultConfiguration.getVersion()) {
                    log.debug("updating default configuration");
                    dataSource.save(defaultConfiguration, id);
                    i.set(defaultConfiguration);
                    deleteCachedStore(configuration);
                }
            }
        }

        for (FilterStoreConfiguration configuration : defaultConfigurationsById.values()) {
            log.debug("inserting new default configuration id: {} key: {} name: {}", configuration.getId(), configuration.getId(), configuration.getName());
            dataSource.save(configuration, configuration.getId());
            configurations.add(configuration);
        }
    }

    private void deleteCachedStore(FilterStoreConfiguration configuration) {
        try {
            Files.deleteIfExists(getPath(configuration));
        } catch (IOException e) {
            throw new UncheckedIOException("failed to delete filter store", e);
        }
    }

    private Map<Integer, FilterStoreConfiguration> loadDefaultConfigurations() {
        try (InputStream in = ResourceHandler.getInputStream(new SimpleResource(defaultFilterStoreConfigurations))) {
            List<FilterStoreConfiguration> configurations = objectMapper.readValue(in, new TypeReference<List<FilterStoreConfiguration>>() {
            });
            return configurations.stream().collect(Collectors.toMap(FilterStoreConfiguration::getId, Function.identity()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private FilterStore loadOrCreate(FilterStoreConfiguration configuration) {
        FilterStore filterStore = load(configuration);
        return filterStore != null ? filterStore : createFilterStore(configuration);
    }

    private FilterStore load(FilterStoreConfiguration configuration) {
        Path path = getPath(configuration);
        if (!path.toFile().exists()) {
            return null;
        }
        try (InputStream in = Files.newInputStream(path)) {
            CryptoService cryptoService = CryptoServiceFactory.getInstance().setKey(systemKey.get()).build();
            FilterStore store = JSONCryptoHandler.decrypt(FilterStore.class, cryptoService, in);
            if (store != null && isIndexedPatternCategory(configuration.getCategory())) {
                store.setSkipContainer(true);
            }
            return store;
        } catch (CryptoException | IOException e) {
            log.error("failed to load {}", configuration.getId(), e);
            return null;
        }
    }

    private void save(FilterStore filterStore, FilterStoreConfiguration configuration) {
        Path path = getPath(configuration);
        try {
            Path tempFile = Files.createTempFile(tmpDir, "eblocker-", ".tmp");
            try (OutputStream out = Files.newOutputStream(tempFile)) {
                CryptoService cryptoService = CryptoServiceFactory.getInstance().setKey(systemKey.get()).build();
                JSONCryptoHandler.encrypt(filterStore, cryptoService, out);
            }
            Files.move(tempFile, path, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.error("Failed to save id: {} name: {}", configuration.getId(), configuration.getName(), e);
        }
    }

    private Path getPath(FilterStoreConfiguration configuration) {
        Integer id = configuration.getId();
        if (id == null) {
            String msg = "Cannot create path in cache directory for FilterStoreConfiguration without ID";
            log.error(msg);
            throw new EblockerException(msg);
        }
        return cacheDirectory.resolve(id + fileSuffix);
    }

    private FilterStore createFilterStore(FilterStoreConfiguration configuration) {
        boolean skipContainer = isIndexedPatternCategory(configuration.getCategory());
        FilterDomainContainer container;
        if (skipContainer) {
            container = new NotLearningFilter();
        } else {
            switch (configuration.getLearningMode()) {
                case ASYNCHRONOUS:
                    container = new AsynchronousLearningFilter(configuration.isLearnForAllDomains());
                    break;
                case SYNCHRONOUS:
                    container = new SynchronousLearningFilter(configuration.isLearnForAllDomains());
                    break;
                default:
                    container = new NotLearningFilter();
            }
        }
        FilterStore filterStore = new FilterStore(container, skipContainer);
        update(filterStore, configuration);
        save(filterStore, configuration);
        return filterStore;
    }

    private void update(FilterStore filterStore, FilterStoreConfiguration configuration) {
        List<EblockerResource> existingResources = filterResources(configuration.getResources());
        if (existingResources.isEmpty()) {
            log.info("No resources available to update filter {}", configuration.getId());
            return;
        }

        if (!updateNecessary(filterStore.getLastUpdate(), existingResources)) {
            log.info("Newer filter definitions are not yet available for filter {}", configuration.getId());
            return;
        }

        try {
            long start = System.currentTimeMillis();
            FilterParser parser = getParser(configuration.getFormat());
            List<Filter> filters = parseFilterDefinitions(parser, existingResources);
            long splitParse = System.currentTimeMillis();
            filters = filterRules(filters, configuration.getRuleFilters());
            long splitFilter = System.currentTimeMillis();
            filterStore.update(filters);
            long stop = System.currentTimeMillis();
            log.debug("updated filter {} in {}ms (parsing: {}ms, filtering: {}, store: {}ms)", configuration.getId(), stop - start, splitParse - start, splitFilter - splitParse, stop - splitFilter);
        } catch (IOException e) {
            log.error("failed to update filter {}", configuration.getId(), e);
        }
    }

    private List<EblockerResource> filterResources(String[] resources) {
        if (resources == null || resources.length == 0) {
            return Collections.emptyList();
        }
        Map<Boolean, List<EblockerResource>> resourceExists = Stream.of(resources)
                .map(SimpleResource::new)
                .collect(Collectors.partitioningBy(ResourceHandler::exists));
        resourceExists.get(false).forEach(resource -> log.error("missing filter resource: {}", resource));
        return resourceExists.get(true);
    }

    private Predicate<Filter> buildRulePredicate(String[] ruleFilters) {
        if (ruleFilters == null || ruleFilters.length == 0) {
            return t -> true;
        }
        Predicate<Filter> cspPredicate = fad -> fad instanceof UrlFilter && ((UrlFilter) fad).getContentSecurityPolicies() != null;
        List<Predicate<Filter>> predicates = new ArrayList<>();
        for (String rule : ruleFilters) {
            if ("csp".equals(rule)) {
                predicates.add(cspPredicate);
            } else if ("!csp".equals(rule)) {
                predicates.add(fad -> !cspPredicate.test(fad));
            }
        }
        return predicates.stream().reduce(Predicate::and).orElse(t -> true);
    }

    private List<Filter> filterRules(List<Filter> filters, String[] ruleFilters) {
        Predicate<Filter> predicate = buildRulePredicate(ruleFilters);
        return filters.stream().filter(predicate).collect(Collectors.toList());
    }

    private boolean updateNecessary(Date lastUpdate, List<EblockerResource> resourcesxs) {
        if (lastUpdate == null) {
            return true;
        }
        return resourcesxs.stream().map(ResourceHandler::getDate).filter(lastUpdate::before).findAny().isPresent();
    }

    private FilterParser getParser(FilterDefinitionFormat format) throws IOException {
        switch (format) {
            case EASYLIST:
                return new FilterParser(EasyListLineParser::new);
            case CSV:
                return new FilterParser(CSVLineParser::new);
            case URL:
                return new FilterParser(UrlLineParser::new);
            default:
                throw new IOException("unknown filter format " + format.name());
        }
    }

    private List<Filter> parseFilterDefinitions(FilterParser parser, List<EblockerResource> resources) throws IOException {
        List<Filter> filters = new ArrayList<>();
        for (EblockerResource resource : resources) {
            try (InputStream inputStream = ResourceHandler.getInputStream(resource)) {
                filters.addAll(parser.parse(inputStream));
            }
        }
        return filters;
    }

    public Runnable getFilterStoreUpdater() {
        return () -> {
            if (cache == null) {
                log.info("Loading filter stores from disk...");
                load();
            } else {
                log.info("Saving current filter configuration to disk ...");
                save();
                log.info("... saving done.");
            }
            log.info("Updating current filter configuration from provided filter lists ...");
            update();
            log.info("... updating done.");
        };
    }

    public Runnable getAsynchronousLearnersUpdater() {
        return () -> {
            Cache currentCache = cache;
            if (currentCache == null) {
                return;
            }
            configurations.stream()
                    .filter(configuration -> FilterLearningMode.ASYNCHRONOUS == configuration.getLearningMode())
                    .map(configuration -> currentCache.storeById.get(configuration.getId()))
                    .filter(store -> store != null && store.getFilter() instanceof Runnable)
                    .map(store -> (Runnable) store.getFilter())
                    .forEach(Runnable::run);
        };
    }

    private static class Cache {
        Map<Integer, FilterStore> storeById = new HashMap<>();
        Map<Integer, String> sourceNameById = new HashMap<>();
        Map<Category, Filter> filterByCategory = new EnumMap<>(Category.class);
        org.eblocker.server.icap.filter.url.QueryParamFilterIndex queryParamFilterIndex =
                org.eblocker.server.icap.filter.url.QueryParamFilterIndex.EMPTY;
    }
}
