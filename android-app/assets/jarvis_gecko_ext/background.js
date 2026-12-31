/* JarvisOS Built-In GeckoView Background Automation Extension */
(function () {
  const NATIVE_APP = "jarvis_os_ext";
  let nativePort = null;

  function connectNativeBridge() {
    try {
      nativePort = browser.runtime.connectNative(NATIVE_APP);
      nativePort.onMessage.addListener(handleCommand);
      nativePort.onDisconnect.addListener(() => {
        nativePort = null;
        setTimeout(connectNativeBridge, 800);
      });
    } catch (_e) {
      setTimeout(connectNativeBridge, 1200);
    }
  }

  function postBack(id, payload) {
    try {
      if (!nativePort) connectNativeBridge();
      if (nativePort) {
        nativePort.postMessage(Object.assign({ id: id || "" }, payload || {}));
      }
    } catch (_e) {}
  }

  async function pickTargetTab(msg) {
    const tabs = await browser.tabs.query({});
    if (!tabs || !tabs.length) return null;
    if (msg && msg.targetUrl) {
      const exact = tabs.find(t => t.url === msg.targetUrl);
      if (exact) return exact;
      try {
        const th = new URL(msg.targetUrl).host;
        const byHost = tabs.find(t => {
          try { return t.url && new URL(t.url).host === th; } catch (_e) { return false; }
        });
        if (byHost) return byHost;
      } catch (_e) {}
    }
    const active = tabs.find(t => t.active);
    return active || tabs[tabs.length - 1];
  }

  async function runInPage(tabId, fnBody) {
    const wrapped = `(function(){try{return Promise.resolve((${fnBody})()).then(function(v){return JSON.stringify(v);}).catch(function(err){return JSON.stringify({ok:false,error:String(err&&err.message||err)});});}catch(e){return JSON.stringify({ok:false,error:String(e&&e.message||e)});}})();`;
    const resArr = await browser.tabs.executeScript(tabId, { code: wrapped, runAt: "document_idle" });
    const raw = Array.isArray(resArr) ? resArr[0] : resArr;
    if (typeof raw === "string") {
      try { return JSON.parse(raw); } catch (_e) { return { ok: true, result: raw }; }
    }
    return { ok: true, result: raw };
  }

  async function handleDomOp(msg) {
    const tab = await pickTargetTab(msg);
    if (!tab || !tab.id) {
      return { ok: false, error: "No active Gecko tab available yet" };
    }
    const op = String(msg.op || "snapshot");
    if (op === "eval") {
      const userCode = String(msg.script || "null");
      return await runInPage(tab.id, `async function(){ var __r = await (async function(){ return (${userCode}); })(); return {ok:true, url:location.href, title:document.title, result: __r}; }`);
    }
    if (op === "get_text") {
      return await runInPage(tab.id, `function(){ return {ok:true, url:location.href, title:document.title, text:(document.body?document.body.innerText:'').slice(0,12000)}; }`);
    }
    if (op === "scroll") {
      const dir = String(msg.text || msg.ref || "down").toLowerCase();
      if (dir === "top" || dir === "bottom" || dir === "up" || dir === "down") {
        return await browser.tabs.sendMessage(tab.id, {
          jarvis_dom_op: "scroll",
          ref: String(msg.ref || ""),
          text: String(msg.text || ""),
        });
      }
      const dy = Number(dir) || 640;
      return await runInPage(tab.id, `function(){ window.scrollBy(0,${dy}); return {ok:true, url:location.href, title:document.title, scrollY:window.scrollY}; }`);
    }
    if (op === "upload_file" || op === "set_file_input") {
      const resp = await browser.tabs.sendMessage(tab.id, {
        jarvis_dom_op: "set_file_input",
        ref: String(msg.ref || ""),
        file_name: String(msg.file_name || "video.mp4"),
        mime_type: String(msg.mime_type || "video/mp4"),
        file_base64: String(msg.file_base64 || ""),
      });
      return resp || { ok: false, error: "File input hook returned empty response" };
    }
    if (op === "click" || op === "type" || op === "submit" || op === "wait_for" || op === "snapshot" || op === "get_text" || op === "press_key" || op === "hover" || op === "select_option" || op === "colab_run") {
      const resp = await browser.tabs.sendMessage(tab.id, {
        jarvis_dom_op: op,
        ref: String(msg.ref || ""),
        text: String(msg.text || ""),
        script: String(msg.script || ""),
      });
      return resp || { ok: false, error: "Empty content script response" };
    }
    return { ok: false, error: "Unsupported DOM op: " + op };
  }

  async function handleCookiesDump(msg) {
    const q = {};
    if (msg.domain) q.domain = String(msg.domain);
    if (msg.url) q.url = String(msg.url);
    let cookies = await browser.cookies.getAll(q);
    if (!cookies.length && q.url) {
      try {
        const host = new URL(q.url).hostname.replace(/^www\./, "");
        cookies = await browser.cookies.getAll({ domain: host });
      } catch (_e) {}
    }
    const header = cookies.map(c => `${c.name}=${c.value}`).join("; ");
    const byDomain = {};
    for (const c of cookies) {
      const d = String(c.domain || "").replace(/^\./, "");
      if (d) byDomain[d] = (byDomain[d] || 0) + 1;
    }
    return {
      ok: true,
      count: cookies.length,
      cookie_header: header,
      by_domain: byDomain,
      cookies: cookies.map(c => ({
        name: c.name,
        value: c.value,
        domain: c.domain,
        path: c.path,
        secure: !!c.secure,
        httpOnly: !!c.httpOnly,
        expirationDate: c.expirationDate || 0,
      })),
    };
  }

  async function handleCookiesImport(msg) {
    const targetUrl = String(msg.url || "https://example.com");
    let imported = 0;
    if (Array.isArray(msg.cookies)) {
      for (const c of msg.cookies) {
        if (!c || !c.name) continue;
        const isHostCookie = String(c.name || "").startsWith("__Host-");
        const isSecureCookie = isHostCookie || String(c.name || "").startsWith("__Secure-") || Boolean(c.secure);
        const dom = String(c.domain || "").replace(/^\./, "");
        const u = (c.url) || (`http${isSecureCookie ? "s" : ""}://${dom || new URL(targetUrl).hostname}${isHostCookie ? "/" : (c.path || "/")}`);
        try {
          const setObj = {
            url: u,
            name: String(c.name),
            value: String(c.value || ""),
            path: isHostCookie ? "/" : (c.path || "/"),
            secure: isSecureCookie,
            httpOnly: Boolean(c.httpOnly),
            expirationDate: c.expirationDate || (Math.floor(Date.now() / 1000) + 86400 * 30),
          };
          if (!isHostCookie && c.domain) setObj.domain = c.domain;
          await browser.cookies.set(setObj);
          imported++;
        } catch (_e) {}
      }
    } else if (msg.cookie_header) {
      for (const part of String(msg.cookie_header).split(";")) {
        const eq = part.indexOf("=");
        if (eq <= 0) continue;
        const nm = part.slice(0, eq).trim();
        const val = part.slice(eq + 1).trim();
        if (!nm) continue;
        try {
          await browser.cookies.set({ url: targetUrl, name: nm, value: val, path: "/", expirationDate: Math.floor(Date.now() / 1000) + 86400 * 30 });
          imported++;
        } catch (_e) {}
      }
    }
    return { ok: true, imported: imported };
  }

  async function handleCookiesClear(msg) {
    const domain = String(msg.domain || "").replace(/^\./, "").toLowerCase();
    const all = await browser.cookies.getAll({});
    let cleared = 0;
    for (const c of all) {
      const cd = String(c.domain || "").replace(/^\./, "").toLowerCase();
      if (!domain || cd === domain || cd.endsWith("." + domain)) {
        const proto = c.secure ? "https" : "http";
        try {
          await browser.cookies.remove({ url: `${proto}://${cd}${c.path || "/"}`, name: c.name });
          cleared++;
        } catch (_e) {}
      }
    }
    return { ok: true, cleared: cleared };
  }

  async function handleUserscriptCmd(msg) {
    const store = await browser.storage.local.get("jarvis_userscripts");
    const list = Array.isArray(store.jarvis_userscripts) ? store.jarvis_userscripts : [];
    const sub = String(msg.action || "list");
    if (sub === "add") {
      const item = {
        id: String(msg.script_id || ("us_" + Date.now())),
        name: String(msg.name || "Custom Script"),
        match: String(msg.match || "*"),
        code: String(msg.code || ""),
        enabled: true,
      };
      const next = list.filter(x => x.id !== item.id);
      next.unshift(item);
      await browser.storage.local.set({ jarvis_userscripts: next });
      return { ok: true, script: item, scripts: next };
    }
    if (sub === "toggle") {
      const next = list.map(x => x.id === msg.script_id ? Object.assign({}, x, { enabled: !x.enabled }) : x);
      await browser.storage.local.set({ jarvis_userscripts: next });
      return { ok: true, scripts: next };
    }
    if (sub === "remove") {
      const next = list.filter(x => x.id !== msg.script_id);
      await browser.storage.local.set({ jarvis_userscripts: next });
      return { ok: true, scripts: next };
    }
    return { ok: true, scripts: list };
  }

  browser.tabs.onUpdated.addListener(async (tabId, changeInfo, tab) => {
    if (changeInfo.status !== "complete" || !tab || !tab.url || !tab.url.startsWith("http")) return;
    try {
      const store = await browser.storage.local.get("jarvis_userscripts");
      const list = Array.isArray(store.jarvis_userscripts) ? store.jarvis_userscripts : [];
      for (const sc of list) {
        if (!sc.enabled || !sc.code) continue;
        const m = String(sc.match || "*").trim();
        if (m === "*" || m === "<all_urls>" || tab.url.toLowerCase().includes(m.toLowerCase())) {
          await browser.tabs.executeScript(tabId, { code: sc.code, runAt: "document_idle" }).catch(() => {});
        }
      }
    } catch (_e) {}
  });

  async function handleCommand(msg) {
    if (!msg || typeof msg !== "object") return;
    const reqId = String(msg.id || "");
    try {
      const cmd = String(msg.cmd || "");
      if (cmd === "ping") {
        postBack(reqId, { ok: true, engine: "geckoview-ext" });
      } else if (cmd === "screenshot") {
        try {
          const dataUrl = await browser.tabs.captureVisibleTab(null, { format: "jpeg", quality: 72 });
          const b64 = String(dataUrl || "").replace(/^data:image\/[^;]+;base64,/, "");
          postBack(reqId, { ok: !!b64, image_base64: b64, mime: "image/jpeg" });
        } catch (se) {
          postBack(reqId, { ok: false, error: String(se && se.message || se) });
        }
      } else if (cmd === "dom_op") {
        postBack(reqId, await handleDomOp(msg));
      } else if (cmd === "get_cookies") {
        postBack(reqId, await handleCookiesDump(msg));
      } else if (cmd === "set_cookies") {
        postBack(reqId, await handleCookiesImport(msg));
      } else if (cmd === "clear_cookies") {
        postBack(reqId, await handleCookiesClear(msg));
      } else if (cmd === "userscript") {
        postBack(reqId, await handleUserscriptCmd(msg));
      } else {
        postBack(reqId, { ok: false, error: "Unknown command: " + cmd });
      }
    } catch (e) {
      postBack(reqId, { ok: false, error: String(e && e.message || e) });
    }
  }

  connectNativeBridge();
})();
