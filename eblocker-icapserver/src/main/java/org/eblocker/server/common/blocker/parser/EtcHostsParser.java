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
package org.eblocker.server.common.blocker.parser;

import com.google.common.net.InetAddresses;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Stream;

public class EtcHostsParser implements DomainParser {

    private static final Set<String> IGNORED_HOSTNAMES = Set.of(
            "localhost",
            "localhost.localdomain",
            "localhost6",
            "localhost6.localdomain6",
            "local",
            "broadcasthost",
            "ip6-localhost",
            "ip6-loopback",
            "ip6-localnet",
            "ip6-mcastprefix",
            "ip6-allnodes",
            "ip6-allrouters",
            "ip6-allhosts"
    );

    @Override
    public Stream<String> parse(Stream<String> lines) {
        return lines.flatMap(EtcHostsParser::parseLine);
    }

    public static Stream<String> parseLine(String rawLine) {
        if (rawLine == null) {
            return Stream.empty();
        }
        String line = stripBomAndComments(rawLine).trim();
        if (line.isEmpty()) {
            return Stream.empty();
        }

        String[] tokens = line.split("\\s+");
        if (tokens.length < 2) {
            return Stream.empty();
        }

        String ipToken = stripIpv6Zone(tokens[0]);
        if (!InetAddresses.isInetAddress(ipToken)) {
            return Stream.empty();
        }

        return Arrays.stream(tokens, 1, tokens.length)
                .map(String::trim)
                .map(EtcHostsParser::stripTrailingDot)
                .filter(host -> !host.isEmpty())
                .filter(host -> !IGNORED_HOSTNAMES.contains(host.toLowerCase(Locale.ROOT)))
                .filter(host -> !InetAddresses.isInetAddress(stripIpv6Zone(host)));
    }

    private static String stripBomAndComments(String rawLine) {
        String s = rawLine;
        if (!s.isEmpty() && s.charAt(0) == '\uFEFF') {
            s = s.substring(1);
        }
        int hashIdx = s.indexOf('#');
        if (hashIdx >= 0) {
            s = s.substring(0, hashIdx);
        }
        s = s.trim();
        if (s.startsWith("!")) {
            return "";
        }
        return s;
    }

    private static String stripIpv6Zone(String token) {
        int pct = token.indexOf('%');
        return pct > 0 ? token.substring(0, pct) : token;
    }

    private static String stripTrailingDot(String host) {
        if (host.length() > 1 && host.endsWith(".")) {
            return host.substring(0, host.length() - 1);
        }
        return host;
    }

}
