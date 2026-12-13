/*
 * Copyright 2026 eBlocker Open Source GmbH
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
package org.eblocker.server.common.blacklist;

import org.eblocker.server.common.blacklist.DomainRule.MatchKind;
import org.eblocker.server.common.blacklist.DomainRule.Tier;
import org.eblocker.server.common.blocker.Format;
import org.eblocker.server.common.data.IpAddress;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Domain-level rule filter supporting AdGuard Home, Pi-hole, EasyList/ABP, /etc/hosts,
 * wildcard, regex, Dnsmasq, Unbound, and RPZ rules without HTTPS interception.
 */
public class DomainRuleSetFilter implements DomainFilter<String> {

    private static final byte[] MAGIC_BYTES = { 'e', 'B', 'l', 'k', 'R', 'u', 'l', '1' };
    private static final int FORMAT_VERSION = 1;

    private final int listId;
    private final String name;
    private final int ruleCount;
    private final boolean hasClientRules;

    private final TierIndex importantAllow;
    private final TierIndex importantBlock;
    private final TierIndex normalAllow;
    private final TierIndex normalBlock;

    private final List<String> canonicalLines;

    public DomainRuleSetFilter(int listId, @Nonnull String name, @Nonnull Collection<DomainRule> rules) {
        this.listId = listId;
        this.name = name != null ? name : ("ruleset-" + listId);

        TierBuilder impAllowBuilder = new TierBuilder();
        TierBuilder impBlockBuilder = new TierBuilder();
        TierBuilder allowBuilder = new TierBuilder();
        TierBuilder blockBuilder = new TierBuilder();

        List<String> lines = new ArrayList<>(rules.size());
        boolean clientRulesFound = false;

        for (DomainRule rule : rules) {
            if (rule.isBadfilter()) {
                continue;
            }
            if (rule.hasClientMatchers()) {
                clientRulesFound = true;
            }
            lines.add(rule.toCanonicalLine());
            switch (rule.getTier()) {
                case IMPORTANT_ALLOW:
                    impAllowBuilder.add(rule);
                    break;
                case IMPORTANT_BLOCK:
                    impBlockBuilder.add(rule);
                    break;
                case ALLOW:
                    allowBuilder.add(rule);
                    break;
                case BLOCK:
                    blockBuilder.add(rule);
                    break;
                default:
                    break;
            }
        }

        this.ruleCount = lines.size();
        this.hasClientRules = clientRulesFound;
        this.importantAllow = impAllowBuilder.build();
        this.importantBlock = impBlockBuilder.build();
        this.normalAllow = allowBuilder.build();
        this.normalBlock = blockBuilder.build();
        this.canonicalLines = Collections.unmodifiableList(lines);
    }

    public boolean hasClientRules() {
        return hasClientRules;
    }

    @Nonnull
    public Tier evaluate(@Nullable String domain,
                         @Nullable String deviceName,
                         @Nullable Collection<IpAddress> clientIps) {
        String normalized = DomainRuleSetParser.normalizeDomain(domain, false);
        if (normalized == null || normalized.isEmpty()) {
            return Tier.NONE;
        }

        List<String> suffixes = computeSuffixes(normalized);

        if (importantAllow.matches(normalized, suffixes, deviceName, clientIps)) {
            return Tier.IMPORTANT_ALLOW;
        }
        if (importantBlock.matches(normalized, suffixes, deviceName, clientIps)) {
            return Tier.IMPORTANT_BLOCK;
        }
        if (normalAllow.matches(normalized, suffixes, deviceName, clientIps)) {
            return Tier.ALLOW;
        }
        if (normalBlock.matches(normalized, suffixes, deviceName, clientIps)) {
            return Tier.BLOCK;
        }
        return Tier.NONE;
    }

    @Nonnull
    public List<String> getBlockedSeedDomains() {
        List<String> seeds = new ArrayList<>();
        Collections.addAll(seeds, normalBlock.exact);
        for (String sub : normalBlock.subtree) {
            seeds.add("." + sub);
        }
        Collections.addAll(seeds, importantBlock.exact);
        for (String sub : importantBlock.subtree) {
            seeds.add("." + sub);
        }
        return seeds;
    }

    public void writeTo(@Nonnull OutputStream out) throws IOException {
        DataOutputStream dos = new DataOutputStream(out);
        dos.write(MAGIC_BYTES);
        dos.writeInt(FORMAT_VERSION);
        dos.writeInt(listId);
        byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
        dos.writeInt(nameBytes.length);
        dos.write(nameBytes);
        dos.writeInt(canonicalLines.size());
        dos.flush();

        BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8));
        for (String line : canonicalLines) {
            writer.write(line);
            writer.write('\n');
        }
        writer.flush();
    }

    @Nonnull
    public static DomainRuleSetFilter readFrom(@Nonnull InputStream in) throws IOException {
        DataInputStream dis = new DataInputStream(in);
        byte[] magic = new byte[MAGIC_BYTES.length];
        dis.readFully(magic);
        if (!Arrays.equals(MAGIC_BYTES, magic)) {
            throw new IOException("Invalid DomainRuleSetFilter magic header");
        }
        int version = dis.readInt();
        if (version != FORMAT_VERSION) {
            throw new IOException("Unsupported DomainRuleSetFilter version: " + version);
        }
        int listId = dis.readInt();
        int nameLen = dis.readInt();
        if (nameLen < 0 || nameLen > 65536) {
            throw new IOException("Invalid DomainRuleSetFilter name length: " + nameLen);
        }
        byte[] nameBytes = new byte[nameLen];
        dis.readFully(nameBytes);
        String name = new String(nameBytes, StandardCharsets.UTF_8);
        int expectedLines = dis.readInt();

        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        List<DomainRule> rules = DomainRuleSetParser.parse(
                reader.lines().limit(Math.max(0, expectedLines)),
                Format.AUTO);
        return new DomainRuleSetFilter(listId, name, rules);
    }

    @Nullable
    @Override
    public Integer getListId() {
        return listId;
    }

    @Nonnull
    @Override
    public String getName() {
        return "(ruleset " + name + ")";
    }

    @Override
    public int getSize() {
        return ruleCount;
    }

    @Nonnull
    @Override
    public Stream<String> getDomains() {
        return canonicalLines.stream();
    }

    @Nonnull
    @Override
    public FilterDecision<String> isBlocked(String domain) {
        Tier tier = evaluate(domain, null, null);
        return new FilterDecision<>(domain, tier.isBlocked(), this);
    }

    @Nonnull
    @Override
    public List<DomainFilter<?>> getChildFilters() {
        return Collections.emptyList();
    }

    /**
     * Computes all domain suffixes from longest to shortest, excluding the full domain itself
     * at index 0 only by returning [domain, parent1, parent2, ...] where index 0 is full domain.
     */
    private static List<String> computeSuffixes(String normalizedDomain) {
        List<String> suffixes = new ArrayList<>(4);
        suffixes.add(normalizedDomain);
        int idx = normalizedDomain.indexOf('.');
        while (idx >= 0 && idx + 1 < normalizedDomain.length()) {
            suffixes.add(normalizedDomain.substring(idx + 1));
            idx = normalizedDomain.indexOf('.', idx + 1);
        }
        return suffixes;
    }

    private static final class TierBuilder {
        final TreeSet<String> exact = new TreeSet<>();
        final TreeSet<String> subtree = new TreeSet<>();
        final TreeSet<String> wildcardSubdomain = new TreeSet<>();
        final List<DomainRule> complexRules = new ArrayList<>();

        void add(DomainRule rule) {
            if (!rule.hasModifiers()) {
                switch (rule.getMatchKind()) {
                    case EXACT:
                        exact.add(rule.getPattern());
                        return;
                    case SUBTREE:
                        subtree.add(rule.getPattern());
                        return;
                    case WILDCARD_SUBDOMAIN:
                        wildcardSubdomain.add(rule.getPattern());
                        return;
                    default:
                        break;
                }
            }
            complexRules.add(rule);
        }

        TierIndex build() {
            return new TierIndex(
                    exact.toArray(new String[0]),
                    subtree.toArray(new String[0]),
                    wildcardSubdomain.toArray(new String[0]),
                    complexRules.isEmpty() ? Collections.emptyList() : List.copyOf(complexRules));
        }
    }

    private static final class TierIndex {
        final String[] exact;
        final String[] subtree;
        final String[] wildcardSubdomain;
        final List<DomainRule> complexRules;

        TierIndex(String[] exact, String[] subtree, String[] wildcardSubdomain, List<DomainRule> complexRules) {
            this.exact = exact;
            this.subtree = subtree;
            this.wildcardSubdomain = wildcardSubdomain;
            this.complexRules = complexRules;
        }

        boolean matches(String normalizedDomain,
                        List<String> suffixes,
                        @Nullable String deviceName,
                        @Nullable Collection<IpAddress> clientIps) {
            if (exact.length > 0 && Arrays.binarySearch(exact, normalizedDomain) >= 0) {
                return true;
            }
            if (subtree.length > 0) {
                for (int i = 0; i < suffixes.size(); i++) {
                    if (Arrays.binarySearch(subtree, suffixes.get(i)) >= 0) {
                        return true;
                    }
                }
            }
            if (wildcardSubdomain.length > 0) {
                // Start at index 1 so *.example.com matches subdomains (sub.example.com) without matching bare example.com
                for (int i = 1; i < suffixes.size(); i++) {
                    if (Arrays.binarySearch(wildcardSubdomain, suffixes.get(i)) >= 0) {
                        return true;
                    }
                }
            }
            if (!complexRules.isEmpty()) {
                for (DomainRule rule : complexRules) {
                    if (rule.matches(normalizedDomain, deviceName, clientIps)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }
}
