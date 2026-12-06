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

import org.eblocker.server.icap.filter.easylist.EasyListPreprocessor;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class FilterParser {

    private final Supplier<FilterLineParser> lineParserSupplier;

    public FilterParser(Supplier<FilterLineParser> lineParserSupplier) {
        this.lineParserSupplier = lineParserSupplier;
    }

    public List<Filter> parse(InputStream in) throws IOException {
        List<Filter> filters = new ArrayList<>();
        parse(in, filters::add);
        return filters;
    }

    public void parse(InputStream in, Consumer<Filter> consumer) throws IOException {
        parse(in, consumer, null);
    }

    public void parse(InputStream in, Consumer<Filter> consumer, Consumer<String> rawLineObserver) throws IOException {
        EasyListPreprocessor preprocessor = new EasyListPreprocessor();
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8), 16384);
        String line;
        while ((line = reader.readLine()) != null) {
            if (!preprocessor.shouldProcessLine(line)) {
                continue;
            }
            if (rawLineObserver != null) {
                rawLineObserver.accept(line);
            }
            Filter parsed = lineParserSupplier.get().parseLine(line);
            if (parsed != null) {
                consumer.accept(parsed);
            }
        }
    }

}
