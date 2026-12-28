/* JarvisOS GeckoView Content Script — DOM Snapshot, Control & Auto-Captcha/Login Guard */
(function () {
  function detectGate() {
    const u = String(location.href || "").toLowerCase();
    if (u.includes("accounts.google.com/v3/signin") || u.includes("/servicelogin")) {
      return "login_required";
    }
    const rec = document.querySelector('iframe[src*="recaptcha"], .g-recaptcha, #cf-turnstile, iframe[src*="turnstile"]');
    if (rec) return "captcha_gate";
    return "";
  }

  function snapshotDom() {
    let idx = 1;
    const els = [];
    document.querySelectorAll('a,button,input,textarea,select,[role="button"],[contenteditable="true"]').forEach(function (el) {
      if (idx > 60) return;
      const r = "e" + idx++;
      el.setAttribute("data-jref", r);
      els.push({
        ref: r,
        tag: el.tagName.toLowerCase(),
        type: el.getAttribute("type") || "",
        label: (el.innerText || el.placeholder || el.getAttribute("aria-label") || el.name || el.value || "").trim().slice(0, 80),
        href: el.href || "",
      });
    });
    return {
      ok: true,
      url: location.href,
      title: document.title,
      gate_detected: detectGate(),
      text: (document.body ? document.body.innerText : "").slice(0, 4800),
      interactive_elements: els,
    };
  }

  function findEl(ref) {
    const r = String(ref || "").trim();
    if (!r) return null;
    let el = document.querySelector('[data-jref="' + r.replace(/"/g, "") + '"]');
    if (el) return el;
    try { el = document.querySelector(r); } catch (_e) {}
    if (el) return el;
    const q = r.toLowerCase();
    return Array.from(document.querySelectorAll('a,button,input,textarea,select,[role="button"],[contenteditable="true"]')).find(function (x) {
      const t = (x.innerText || x.value || x.placeholder || x.getAttribute("aria-label") || x.name || x.title || "").toLowerCase();
      return t.includes(q);
    }) || null;
  }

  function setInputValue(el, v, doSubmit) {
    el.focus();
    if (el.isContentEditable) {
      el.textContent = v;
      el.dispatchEvent(new Event("input", { bubbles: true }));
    } else {
      const proto = el.tagName === "TEXTAREA" ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
      const desc = Object.getOwnPropertyDescriptor(proto, "value");
      if (desc && desc.set) desc.set.call(el, v);
      else el.value = v;
      el.dispatchEvent(new Event("input", { bubbles: true }));
      el.dispatchEvent(new Event("change", { bubbles: true }));
    }
    if (doSubmit) {
      if (el.form) {
        if (typeof el.form.requestSubmit === "function") el.form.requestSubmit();
        else el.form.submit();
      } else {
        el.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", code: "Enter", keyCode: 13, bubbles: true }));
      }
    }
  }

  browser.runtime.onMessage.addListener(function (msg) {
    if (!msg || !msg.jarvis_dom_op) return;
    const op = msg.jarvis_dom_op;
    const ref = String(msg.ref || "");
    const text = String(msg.text || "");

    if (op === "snapshot") {
      return Promise.resolve(snapshotDom());
    }
    if (op === "click") {
      const el = findEl(ref);
      if (!el) return Promise.resolve({ ok: false, error: "Element not found: " + ref, url: location.href });
      el.scrollIntoView({ block: "center" });
      ["pointerdown", "mousedown", "mouseup", "click"].forEach(function (ev) {
        el.dispatchEvent(new MouseEvent(ev, { bubbles: true, cancelable: true, view: window }));
      });
      if (typeof el.click === "function") el.click();
      return new Promise(function (resolve) {
        setTimeout(function () { resolve(snapshotDom()); }, 450);
      });
    }
    if (op === "type" || op === "submit") {
      const doSub = op === "submit" || text.endsWith("\n");
      const clean = text.replace(/\n$/, "");
      const el = findEl(ref) || document.querySelector('input:not([type="hidden"]),textarea,[contenteditable="true"]');
      if (!el) return Promise.resolve({ ok: false, error: "Input element not found: " + ref, url: location.href });
      setInputValue(el, clean, doSub);
      if (!doSub) return Promise.resolve({ ok: true, filled: ref || el.name || el.tagName, url: location.href });
      return new Promise(function (resolve) {
        setTimeout(function () { resolve(snapshotDom()); }, 900);
      });
    }
    if (op === "wait_for") {
      const timeoutMs = Math.max(500, Math.min(12000, Number(text) || 5000));
      const t0 = Date.now();
      return new Promise(function (resolve) {
        (function tick() {
          const hit = findEl(ref) || ((document.body && document.body.innerText || "").toLowerCase().includes(ref.toLowerCase()) ? document.body : null);
          if (hit) {
            const snap = snapshotDom();
            snap.matched = ref;
            return resolve(snap);
          }
          if (Date.now() - t0 >= timeoutMs) {
            return resolve({ ok: false, timeout: true, error: "Timed out waiting for: " + ref, url: location.href });
          }
          setTimeout(tick, 300);
        })();
      });
    }
  });
})();
