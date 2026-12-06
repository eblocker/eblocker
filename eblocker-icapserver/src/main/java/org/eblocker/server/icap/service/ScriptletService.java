/*
 * Copyright 2021 eBlocker Open Source UG (haftungsbeschraenkt)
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
package org.eblocker.server.icap.service;

import com.google.inject.Inject;
import com.google.inject.name.Named;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Responsible for:
 * <ul>
 *     <li>Finding, aliasing (uBO + AdGuard names), and caching scriptlet templates</li>
 *     <li>Providing safe built-in fallbacks for high-impact modern anti-adblock scriptlets</li>
 *     <li>Safely inserting escaped parameters into scriptlets</li>
 *     <li>Wrapping scriptlets in an exception handler</li>
 * </ul>
 */
public class ScriptletService {

    private static final String MISSING_SENTINEL = "\0MISSING";

    /**
     * Maps AdGuard and uBlock Origin alias names to canonical filenames in {@code /opt/eblocker-lists/scriptlets}.
     */
    private static final Map<String, String> ALIASES;

    /**
     * Built-in safe uBO/AdGuard-compatible scriptlets used when the corresponding file is not present
     * in the on-disk scriptlet directory (e.g. newer uBO/AdGuard anti-adblock scriptlets added after
     * eBlocker's bundled 2023 scriptlet pack).
     */
    private static final Map<String, String> BUILTINS;

    static {
        Map<String, String> a = new HashMap<>();
        // AdGuard -> uBO on-disk scriptlet equivalents
        a.put("prevent-settimeout", "nostif");
        a.put("prevent-setinterval", "nosiif");
        a.put("prevent-addeventlistener", "aeld");
        a.put("prevent-fetch", "no-fetch-if");
        a.put("prevent-xhr", "no-xhr-if");
        a.put("prevent-eval-if", "noeval-if");
        a.put("prevent-requestanimationframe", "norafif");
        a.put("adjust-setinterval", "nano-sib");
        a.put("adjust-settimeout", "nano-stb");
        a.put("remove-cookie", "cookie-remover");
        a.put("set-constant", "set");
        a.put("abort-current-inline-script", "acis");
        a.put("abort-current-script", "acs");
        a.put("abort-on-property-read", "aopr");
        a.put("abort-on-property-write", "aopw");
        a.put("abort-on-stack-trace", "aost");
        a.put("prevent-refresh", "refresh-defuser");
        a.put("remove-attr", "ra");
        a.put("remove-class", "rc");
        a.put("no-settimeout-if", "nostif");
        a.put("no-setinterval-if", "nosiif");
        a.put("no-requestanimationframe-if", "norafif");
        a.put("prevent-window-open", "nowoif");
        a.put("no-window-open-if", "nowoif");
        a.put("set-cookie-reload", "set-cookie");
        a.put("remove-node-text", "rmnt");
        a.put("prevent-bab", "bab-defuser");
        a.put("nobab", "bab-defuser");
        a.put("nobab2", "bab-defuser");
        a.put("noeval-silent", "noeval");
        ALIASES = Collections.unmodifiableMap(a);

        Map<String, String> b = new HashMap<>();
        b.put("nowoif",
                "(function() {\n"
                        + "    let raw = '{{1}}';\n"
                        + "    if (raw === '{{1}}') { raw = ''; }\n"
                        + "    let invert = false;\n"
                        + "    if (raw.startsWith('!')) { invert = true; raw = raw.slice(1); }\n"
                        + "    const thirdPartyOnly = (raw === '__3P__');\n"
                        + "    let re = null;\n"
                        + "    if (!thirdPartyOnly) {\n"
                        + "        if (raw === '') {\n"
                        + "            re = /.*/;\n"
                        + "        } else if (/^\\/.+\\/[gimsuy]*$/.test(raw)) {\n"
                        + "            const last = raw.lastIndexOf('/');\n"
                        + "            re = new RegExp(raw.slice(1, last), raw.slice(last + 1));\n"
                        + "        } else {\n"
                        + "            re = new RegExp(raw.replace(/[.*+?^${}()|[\\]\\\\]/g, '\\\\$&'));\n"
                        + "        }\n"
                        + "    }\n"
                        + "    const delayRaw = '{{2}}';\n"
                        + "    const hasDelay = delayRaw !== '' && delayRaw !== '{{2}}' && !isNaN(Number(delayRaw));\n"
                        + "    const getBaseDomain = function(h) {\n"
                        + "        const parts = String(h || '').toLowerCase().split('.').filter(Boolean);\n"
                        + "        return parts.length >= 2 ? parts.slice(-2).join('.') : parts.join('.');\n"
                        + "    };\n"
                        + "    const pageBase = getBaseDomain(location.hostname);\n"
                        + "    const isBlocked = function(url, target) {\n"
                        + "        const u = String(url || '');\n"
                        + "        const t = String(target || '');\n"
                        + "        let matched;\n"
                        + "        if (thirdPartyOnly) {\n"
                        + "            try {\n"
                        + "                const parsed = new URL(u, location.href);\n"
                        + "                matched = getBaseDomain(parsed.hostname) !== pageBase;\n"
                        + "            } catch (e) {\n"
                        + "                matched = false;\n"
                        + "            }\n"
                        + "        } else {\n"
                        + "            matched = re.test(u) || (t !== '' && re.test(t)) || re.test(u + ' ' + t);\n"
                        + "        }\n"
                        + "        return matched !== invert;\n"
                        + "    };\n"
                        + "    const isNewTabTarget = function(t) {\n"
                        + "        if (!t) { return false; }\n"
                        + "        const low = String(t).toLowerCase();\n"
                        + "        return low !== '_self' && low !== '_parent' && low !== '_top';\n"
                        + "    };\n"
                        + "    const origOpen = window.open;\n"
                        + "    window.open = function(url, target) {\n"
                        + "        const u = String(url || '');\n"
                        + "        const t = String(target || '');\n"
                        + "        if (isBlocked(u, t)) {\n"
                        + "            if (hasDelay) {\n"
                        + "                return { closed: false, close: function(){ this.closed = true; }, focus: function(){}, blur: function(){}, location: { href: u } };\n"
                        + "            }\n"
                        + "            return null;\n"
                        + "        }\n"
                        + "        return origOpen.apply(this, arguments);\n"
                        + "    };\n"
                        + "    const origElClick = HTMLElement.prototype.click;\n"
                        + "    HTMLElement.prototype.click = function() {\n"
                        + "        if (this && this.tagName === 'A' && isNewTabTarget(this.target)) {\n"
                        + "            const href = this.href || this.getAttribute('href') || '';\n"
                        + "            if (isBlocked(href, this.target)) {\n"
                        + "                return;\n"
                        + "            }\n"
                        + "        }\n"
                        + "        return origElClick.apply(this, arguments);\n"
                        + "    };\n"
                        + "    const origDispatch = EventTarget.prototype.dispatchEvent;\n"
                        + "    EventTarget.prototype.dispatchEvent = function(ev) {\n"
                        + "        if (this && this.tagName === 'A' && ev && ev.type === 'click' && !ev.isTrusted && isNewTabTarget(this.target)) {\n"
                        + "            const href = this.href || this.getAttribute('href') || '';\n"
                        + "            if (isBlocked(href, this.target)) {\n"
                        + "                return false;\n"
                        + "            }\n"
                        + "        }\n"
                        + "        return origDispatch.apply(this, arguments);\n"
                        + "    };\n"
                        + "    const origSubmit = HTMLFormElement.prototype.submit;\n"
                        + "    HTMLFormElement.prototype.submit = function() {\n"
                        + "        if (this && isNewTabTarget(this.target)) {\n"
                        + "            const act = this.action || this.getAttribute('action') || '';\n"
                        + "            if (isBlocked(act, this.target)) {\n"
                        + "                return;\n"
                        + "            }\n"
                        + "        }\n"
                        + "        return origSubmit.apply(this, arguments);\n"
                        + "    };\n"
                        + "})();");

        b.put("set-cookie",
                "(function() {\n"
                        + "    const name = '{{1}}';\n"
                        + "    if (!name || name === '{{1}}') { return; }\n"
                        + "    let val = '{{2}}';\n"
                        + "    if (val === '{{2}}') { val = '1'; }\n"
                        + "    const low = val.toLowerCase();\n"
                        + "    const allowed = new Set(['0','1','2','3','true','false','yes','no','y','n','ok','on','off',"
                        + "'accept','accepted','reject','rejected','decline','declined','allow','allowed','deny','denied',"
                        + "'necessary','required','essential','functional','mandatory','none','dismiss','dismissed',"
                        + "'close','closed','hide','hidden','optout','opt-out','granted','all','$remove$']);\n"
                        + "    if (!allowed.has(low)) { return; }\n"
                        + "    const path = '{{3}}';\n"
                        + "    const p = (path && path !== '{{3}}') ? path : '/';\n"
                        + "    if (low === '$remove$') {\n"
                        + "        document.cookie = name + '=; Max-Age=0; path=' + p;\n"
                        + "    } else {\n"
                        + "        document.cookie = name + '=' + val + '; path=' + p + '; SameSite=Lax';\n"
                        + "    }\n"
                        + "})();");

        b.put("set-local-storage-item",
                "(function() {\n"
                        + "    const key = '{{1}}';\n"
                        + "    if (!key || key === '{{1}}') { return; }\n"
                        + "    const val = '{{2}}';\n"
                        + "    if (val === '{{2}}') { return; }\n"
                        + "    const low = val.toLowerCase();\n"
                        + "    const allowed = new Set(['0','1','2','3','true','false','yes','no','y','n','ok','on','off',"
                        + "'accept','accepted','reject','rejected','decline','declined','allow','allowed','deny','denied',"
                        + "'necessary','required','essential','functional','mandatory','none','dismiss','dismissed',"
                        + "'close','closed','hide','hidden','optout','opt-out','granted','all','emptyarr','emptyobj','$remove$']);\n"
                        + "    if (!allowed.has(low)) { return; }\n"
                        + "    if (low === '$remove$') { localStorage.removeItem(key); }\n"
                        + "    else if (low === 'emptyarr') { localStorage.setItem(key, '[]'); }\n"
                        + "    else if (low === 'emptyobj') { localStorage.setItem(key, '{}'); }\n"
                        + "    else { localStorage.setItem(key, val); }\n"
                        + "})();");

        b.put("set-session-storage-item",
                "(function() {\n"
                        + "    const key = '{{1}}';\n"
                        + "    if (!key || key === '{{1}}') { return; }\n"
                        + "    const val = '{{2}}';\n"
                        + "    if (val === '{{2}}') { return; }\n"
                        + "    const low = val.toLowerCase();\n"
                        + "    const allowed = new Set(['0','1','2','3','true','false','yes','no','ok','true','false','none','dismiss','accepted','rejected','$remove$']);\n"
                        + "    if (!allowed.has(low)) { return; }\n"
                        + "    if (low === '$remove$') { sessionStorage.removeItem(key); }\n"
                        + "    else { sessionStorage.setItem(key, val); }\n"
                        + "})();");

        b.put("noeval",
                "(function() {\n"
                        + "    window.eval = function() { return undefined; };\n"
                        + "})();");

        b.put("bab-defuser",
                "(function() {\n"
                        + "    const origSetTimeout = window.setTimeout;\n"
                        + "    window.setTimeout = function(fn, delay) {\n"
                        + "        const s = typeof fn === 'function' ? fn.toString() : String(fn || '');\n"
                        + "        if (/blockadblock|fuckadblock|adBlockDetected|babasbm/i.test(s)) { return 0; }\n"
                        + "        return origSetTimeout.apply(this, arguments);\n"
                        + "    };\n"
                        + "    const noop = function(){};\n"
                        + "    const stub = { on: function(d, fn){ if (!d && typeof fn === 'function') fn(); return stub; }, onDetected: function(){ return stub; }, onNotDetected: function(fn){ if (typeof fn === 'function') fn(); return stub; }, check: noop, emitEvent: noop, setOption: noop };\n"
                        + "    try { Object.defineProperty(window, 'blockAdBlock', { value: stub, configurable: true }); } catch(e){}\n"
                        + "    try { Object.defineProperty(window, 'fuckAdBlock', { value: stub, configurable: true }); } catch(e){}\n"
                        + "    try { Object.defineProperty(window, 'canRunAds', { value: true, configurable: true }); } catch(e){}\n"
                        + "})();");

        b.put("rmnt",
                "(function() {\n"
                        + "    const nodeName = '{{1}}'.toUpperCase();\n"
                        + "    const needle = '{{2}}';\n"
                        + "    if (!nodeName || nodeName === '{{1}}' || !needle || needle === '{{2}}') { return; }\n"
                        + "    const re = /^\\/.+\\/$/.test(needle) ? new RegExp(needle.slice(1, -1)) : new RegExp(needle.replace(/[.*+?^${}()|[\\]\\\\]/g, '\\\\$&'));\n"
                        + "    const prune = (root) => {\n"
                        + "        if (!root || !root.querySelectorAll) return;\n"
                        + "        root.querySelectorAll(nodeName).forEach(el => {\n"
                        + "            if (el !== document.currentScript && re.test(el.textContent || '')) {\n"
                        + "                el.textContent = '';\n"
                        + "                if (el.parentNode) el.parentNode.removeChild(el);\n"
                        + "            }\n"
                        + "        });\n"
                        + "    };\n"
                        + "    const mo = new MutationObserver(muts => {\n"
                        + "        for (const m of muts) {\n"
                        + "            for (const n of m.addedNodes) {\n"
                        + "                if (n.nodeType === 1) {\n"
                        + "                    if (n.nodeName === nodeName && re.test(n.textContent || '')) {\n"
                        + "                        n.textContent = '';\n"
                        + "                        if (n.parentNode) n.parentNode.removeChild(n);\n"
                        + "                    } else {\n"
                        + "                        prune(n);\n"
                        + "                    }\n"
                        + "                }\n"
                        + "            }\n"
                        + "        }\n"
                        + "    });\n"
                        + "    mo.observe(document.documentElement || document, { childList: true, subtree: true });\n"
                        + "})();");

        BUILTINS = Collections.unmodifiableMap(b);
    }

    private final Path scriptletDirectory;
    private final ConcurrentHashMap<String, String> templateCache = new ConcurrentHashMap<>();

    @Inject
    public ScriptletService(@Named("scriptlets.directory") String scriptletDirectory) {
        this.scriptletDirectory = Path.of(scriptletDirectory);
    }

    public String resolve(String parameterList) throws IOException {
        if (parameterList == null || parameterList.trim().isEmpty()) {
            throw new IllegalArgumentException("Expected at least a scriptlet name in parameter list");
        }
        // Split parameter list by comma + optional whitespace, except when preceded by a backslash
        String[] parameters = parameterList.split("(?<!\\\\),\\s*");
        String rawName = parameters[0].trim();
        if (rawName.isEmpty()) {
            throw new IllegalArgumentException("Expected at least a scriptlet name in parameter list");
        }

        String normalized = rawName;
        if (normalized.endsWith(".js")) {
            normalized = normalized.substring(0, normalized.length() - 3);
        }
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (lower.startsWith("trusted-") || normalized.contains("/") || normalized.contains("\\") || normalized.contains("..")) {
            throw new NoSuchFileException(rawName);
        }

        String template = loadTemplate(normalized, lower);
        if (template == null) {
            throw new NoSuchFileException(scriptletDirectory.resolve(normalized + ".js").toString());
        }

        String scriptlet = template;
        for (int i = 1; i < parameters.length; i++) {
            String value = parameters[i].trim().replace("\\,", ",");
            String placeholder = "{{" + i + "}}";
            String safeValue = escapeForJsSingleQuote(value);
            // Replace inside single-quoted placeholders with JS-safe escaping; keep unquoted substitution clean
            if (scriptlet.contains("'" + placeholder + "'")) {
                scriptlet = StringUtils.replaceOnce(scriptlet, "'" + placeholder + "'", "'" + safeValue + "'");
            } else {
                scriptlet = StringUtils.replaceOnce(scriptlet, placeholder, safeValue);
            }
        }
        return wrapExceptionHandler(scriptlet);
    }

    private String loadTemplate(String normalized, String lower) {
        String cached = templateCache.get(lower);
        if (cached != null) {
            return MISSING_SENTINEL.equals(cached) ? null : cached;
        }

        String loaded = readFromDiskIfExists(normalized);
        if (loaded == null && !normalized.equals(lower)) {
            loaded = readFromDiskIfExists(lower);
        }
        String aliased = ALIASES.get(lower);
        if (loaded == null && aliased != null) {
            loaded = readFromDiskIfExists(aliased);
        }
        if (loaded == null) {
            loaded = BUILTINS.get(lower);
        }
        if (loaded == null && aliased != null) {
            loaded = BUILTINS.get(aliased);
        }

        templateCache.put(lower, loaded != null ? loaded : MISSING_SENTINEL);
        return loaded;
    }

    private String readFromDiskIfExists(String name) {
        Path path = scriptletDirectory.resolve(name + ".js");
        if (Files.isRegularFile(path)) {
            try {
                return Files.readString(path);
            } catch (IOException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String escapeForJsSingleQuote(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\'':
                    sb.append("\\'");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                default:
                    sb.append(c);
            }
        }
        // Prevent any parameter from prematurely closing an inline <script> tag
        return sb.toString().replace("</", "<\\/");
    }

    private String wrapExceptionHandler(String scriptlet) {
        return "try {\n" + scriptlet + "\n} catch ( e ) { }\n";
    }
}
