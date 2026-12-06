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
package org.eblocker.server.icap.transaction;

import java.util.ArrayList;
import java.util.List;

/**
 * This class collects Strings which shall be injected into HTTP Responses before the last body tag
 */
public class Injections {

    private List<String> injections = new ArrayList<String>();
    private List<String> headInjections = new ArrayList<String>();

    public Injections() {

    }

    public void inject(String injection) {
        injections.add(injection);
    }

    public List<String> getInjections() {
        return injections;
    }

    public void injectHead(String injection) {
        headInjections.add(injection);
    }

    public List<String> getHeadInjections() {
        return headInjections;
    }
}
