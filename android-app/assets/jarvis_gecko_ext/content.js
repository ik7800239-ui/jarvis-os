/* JarvisOS GeckoView Content Script — Brain+Eyes DOM Snapshot, Shadow/Iframe Control, React Input & Wait */
(function () {
  if (window.__JARVIS_CS_V846__) return;
  window.__JARVIS_CS_V846__ = true;

  function detectGate() {
    const u = String(location.href || "").toLowerCase();
    if (u.includes("accounts.google.com/v3/signin") || u.includes("/servicelogin")) {
      return "login_required";
    }
    const rec = document.querySelector('iframe[src*="recaptcha"], .g-recaptcha, #cf-turnstile, iframe[src*="turnstile"]');
    if (rec) return "captcha_gate";
    return "";
  }

  function collectRoots() {
    const roots = [document];
    const seen = new Set(roots);
    function scan(root) {
      let nodes = [];
      try { nodes = root.querySelectorAll("*"); } catch (_e) { return; }
      for (let i = 0; i < nodes.length && roots.length < 48; i++) {
        const n = nodes[i];
        if (n.shadowRoot && !seen.has(n.shadowRoot)) {
          seen.add(n.shadowRoot);
          roots.push(n.shadowRoot);
          scan(n.shadowRoot);
        }
        if (n.tagName === "IFRAME") {
          try {
            const doc = n.contentDocument || (n.contentWindow && n.contentWindow.document);
            if (doc && !seen.has(doc)) {
              seen.add(doc);
              roots.push(doc);
              scan(doc);
            }
          } catch (_cross) {}
        }
      }
    }
    scan(document);
    return roots;
  }

  function isVisible(el) {
    try {
      const cls = String(el.className || "");
      const isCodeSurface = cls.indexOf("monaco-editor") >= 0 || cls.indexOf("inputarea") >= 0
        || cls.indexOf("cm-editor") >= 0 || cls.indexOf("CodeMirror") >= 0;
      const r = el.getBoundingClientRect();
      if (!r) return false;
      if (!isCodeSurface && (r.width < 2 || r.height < 2)) return false;
      const st = getComputedStyle(el);
      if (!st || st.display === "none" || st.visibility === "hidden") return false;
      if (!isCodeSurface && parseFloat(st.opacity || "1") <= 0.02) return false;
      if (r.bottom < -400 || r.top > window.innerHeight + 1200) return false;
      return true;
    } catch (_e) {
      return true;
    }
  }

  function snapshotDom() {
    const selector = 'a,button,input,textarea,select,[role="button"],[role="link"],[role="tab"],[role="menuitem"],[role="option"],[role="combobox"],[role="textbox"],[role="radio"],[role="checkbox"],[role="switch"],md-filled-button,md-text-button,md-outlined-button,md-icon-button,md-radio,mwc-button,paper-icon-button,colab-run-button,.monaco-editor,.cm-editor,.CodeMirror,[contenteditable="true"],[tabindex]:not([tabindex="-1"])';
    const raw = [];
    const seenEls = new Set();
    collectRoots().forEach(function (root) {
      let list = [];
      try { list = root.querySelectorAll(selector); } catch (_e) {}
      for (let i = 0; i < list.length; i++) {
        const el = list[i];
        if (seenEls.has(el)) continue;
        seenEls.add(el);
        if (isVisible(el)) raw.push(el);
      }
    });
    // Sort in-viewport elements first, then by vertical top coordinate
    const vh = window.innerHeight || 800;
    raw.sort(function (a, b) {
      const ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
      const ia = (ra.top >= 0 && ra.top <= vh) ? 0 : 1;
      const ib = (rb.top >= 0 && rb.top <= vh) ? 0 : 1;
      if (ia !== ib) return ia - ib;
      return ra.top - rb.top || ra.left - rb.left;
    });

    let idx = 1;
    const els = [];
    for (let i = 0; i < raw.length && idx <= 140; i++) {
      const el = raw[i];
      const r = "e" + idx++;
      try { el.setAttribute("data-jref", r); } catch (_e) {}
      const rect = el.getBoundingClientRect();
      const isMonaco = el.classList && el.classList.contains("monaco-editor");
      const monacoText = isMonaco ? ((el.querySelector(".view-lines") && el.querySelector(".view-lines").innerText) || "Monaco Code Cell") : "";
      const lbl = (monacoText || el.innerText || el.textContent || el.value || el.placeholder || el.getAttribute("aria-label") || el.getAttribute("title") || el.name || "").replace(/\s+/g, " ").trim().slice(0, 90);
      els.push({
        ref: r,
        tag: isMonaco ? "monaco-editor" : (el.tagName || "").toLowerCase(),
        type: el.getAttribute("type") || "",
        role: el.getAttribute("role") || "",
        label: lbl,
        aria_label: (el.getAttribute("aria-label") || "").slice(0, 70),
        placeholder: (el.getAttribute("placeholder") || "").slice(0, 60),
        data_testid: (el.getAttribute("data-testid") || "").slice(0, 60),
        disabled: Boolean(el.disabled || el.getAttribute("aria-disabled") === "true"),
        href: el.href || "",
        x: Math.round(rect.left),
        y: Math.round(rect.top),
        w: Math.round(rect.width),
        h: Math.round(rect.height),
        cx: Math.round(rect.left + rect.width / 2),
        cy: Math.round(rect.top + rect.height / 2),
      });
    }

    const videos = [];
    const images = [];
    try {
      document.querySelectorAll("video, video source").forEach(function (v) {
        const s = v.currentSrc || v.src || "";
        if (s && videos.indexOf(s) < 0 && videos.length < 10) videos.push(s);
      });
      document.querySelectorAll("img").forEach(function (im) {
        const rc = im.getBoundingClientRect();
        const s = im.currentSrc || im.src || "";
        if (s && (rc.width >= 80 || rc.height >= 80) && images.indexOf(s) < 0 && images.length < 10) images.push(s);
      });
    } catch (_m) {}

    return {
      ok: true,
      url: location.href,
      title: document.title,
      gate_detected: detectGate(),
      scroll: { y: Math.round(window.scrollY || 0), height: document.documentElement ? document.documentElement.scrollHeight : 0, vw: window.innerWidth, vh: vh },
      media: { videos: videos, images: images },
      text: (document.body ? document.body.innerText : "").slice(0, 8000),
      interactive_elements: els,
    };
  }

  function findEl(ref) {
    const r = String(ref || "").trim();
    if (!r) return null;
    if (r.indexOf("xy:") === 0) {
      const pts = r.slice(3).split(",");
      const x = parseFloat(pts[0]), y = parseFloat(pts[1]);
      if (!isNaN(x) && !isNaN(y)) return document.elementFromPoint(x, y);
    }
    const roots = collectRoots();
    const qClean = r.replace(/"/g, "");
    for (let i = 0; i < roots.length; i++) {
      try {
        const byRef = roots[i].querySelector('[data-jref="' + qClean + '"]');
        if (byRef) return byRef;
      } catch (_e) {}
    }
    for (let i = 0; i < roots.length; i++) {
      try {
        const byCss = roots[i].querySelector(r);
        if (byCss) return byCss;
      } catch (_e) {}
    }
    const q = r.toLowerCase();
    for (let i = 0; i < roots.length; i++) {
      let cands = [];
      try { cands = Array.from(roots[i].querySelectorAll('a,button,input,textarea,select,[role="button"],[role="tab"],[role="menuitem"],[role="option"],[contenteditable="true"]')); } catch (_e) {}
      const hit = cands.find(function (x) {
        if (!isVisible(x)) return false;
        const t = [x.innerText, x.value, x.placeholder, x.getAttribute("aria-label"), x.getAttribute("data-testid"), x.name, x.title].join(" ").toLowerCase();
        return t.indexOf(q) >= 0;
      });
      if (hit) return hit;
    }
    return null;
  }

  function firePointerClick(el, cx, cy) {
    try { el.scrollIntoView({ block: "center", behavior: "instant" }); } catch (_e) { try { el.scrollIntoView({ block: "center" }); } catch (_e2) {} }
    const rect = el.getBoundingClientRect ? el.getBoundingClientRect() : { left: 0, top: 0, width: 10, height: 10 };
    const x = typeof cx === "number" && !isNaN(cx) ? cx : Math.round(rect.left + rect.width / 2);
    const y = typeof cy === "number" && !isNaN(cy) ? cy : Math.round(rect.top + rect.height / 2);
    ["pointerdown", "mousedown", "pointerup", "mouseup", "click"].forEach(function (ev) {
      try {
        const Ctor = ev.indexOf("pointer") === 0 && typeof PointerEvent === "function" ? PointerEvent : MouseEvent;
        el.dispatchEvent(new Ctor(ev, { bubbles: true, cancelable: true, view: window, clientX: x, clientY: y, button: 0 }));
      } catch (_e3) {}
    });
    if (typeof el.click === "function") el.click();
  }

  function injectCodeIntoMonaco(editorRoot, v) {
    const monacoBox = (editorRoot && editorRoot.classList && editorRoot.classList.contains("monaco-editor"))
      ? editorRoot
      : (editorRoot && editorRoot.closest ? editorRoot.closest(".monaco-editor") : null);
    const area = (monacoBox && monacoBox.querySelector("textarea.inputarea, textarea"))
      || (editorRoot && editorRoot.tagName === "TEXTAREA" ? editorRoot : null);
    try {
      const viewLines = (monacoBox && monacoBox.querySelector(".view-lines")) || monacoBox;
      if (viewLines) firePointerClick(viewLines);
    } catch (_c) {}
    if (area) {
      try { area.focus(); } catch (_f) {}
    }

    // 1. Update page-world Monaco Editor instance directly (Firefox/Gecko Xray unwrap via wrappedJSObject)
    try {
      const pw = (typeof window !== "undefined" && window.wrappedJSObject) ? window.wrappedJSObject : window;
      const monacoObj = pw && pw.monaco;
      if (monacoObj && monacoObj.editor) {
        const eds = typeof monacoObj.editor.getEditors === "function" ? monacoObj.editor.getEditors() : [];
        let targetEd = null;
        for (let i = 0; i < eds.length; i++) {
          const dn = eds[i] && typeof eds[i].getDomNode === "function" ? eds[i].getDomNode() : null;
          if (dn && (dn === monacoBox || (monacoBox && (monacoBox.contains(dn) || dn.contains(monacoBox))))) {
            targetEd = eds[i];
            break;
          }
        }
        if (!targetEd && eds.length) {
          targetEd = eds.find(function (e) { try { return e.hasTextFocus && e.hasTextFocus(); } catch (_x) { return false; } }) || eds[eds.length - 1];
        }
        if (targetEd) {
          try { targetEd.focus(); } catch (_ef) {}
          const model = typeof targetEd.getModel === "function" ? targetEd.getModel() : null;
          if (model && typeof model.setValue === "function") {
            model.setValue(v);
            return true;
          }
          if (typeof targetEd.setValue === "function") {
            targetEd.setValue(v);
            return true;
          }
        }
        const models = typeof monacoObj.editor.getModels === "function" ? monacoObj.editor.getModels() : [];
        if (models.length) {
          const allBoxes = Array.from(document.querySelectorAll(".monaco-editor"));
          const bIdx = monacoBox ? Math.max(0, allBoxes.indexOf(monacoBox)) : models.length - 1;
          const m = models[Math.min(bIdx, models.length - 1)] || models[models.length - 1];
          if (m && typeof m.setValue === "function") {
            m.setValue(v);
            return true;
          }
        }
      }
    } catch (_xm) {}

    // 2. Fallback via DataTransfer paste / execCommand on Monaco inputarea
    if (area) {
      try {
        area.focus();
        if (document.execCommand) {
          document.execCommand("selectAll", false, null);
          if (document.execCommand("insertText", false, v)) return true;
        }
      } catch (_ex) {}
      try {
        const dt = new DataTransfer();
        dt.setData("text/plain", v);
        area.dispatchEvent(new ClipboardEvent("paste", { bubbles: true, cancelable: true, clipboardData: dt }));
        return true;
      } catch (_cp) {}
    }
    return false;
  }

  function parseKeyCombo(comboRaw) {
    const parts = String(comboRaw || "Enter").split("+").map(function (p) { return p.trim(); }).filter(Boolean);
    const out = { key: "Enter", code: "Enter", keyCode: 13, ctrlKey: false, shiftKey: false, altKey: false, metaKey: false };
    parts.forEach(function (part) {
      const low = part.toLowerCase();
      if (low === "ctrl" || low === "control") out.ctrlKey = true;
      else if (low === "shift") out.shiftKey = true;
      else if (low === "alt" || low === "option") out.altKey = true;
      else if (low === "meta" || low === "cmd" || low === "command") out.metaKey = true;
      else {
        const cap = low === "enter" ? "Enter" : low === "escape" || low === "esc" ? "Escape" : low === "tab" ? "Tab"
          : low === "backspace" ? "Backspace" : low === "arrowdown" ? "ArrowDown" : low === "arrowup" ? "ArrowUp"
          : low === "space" ? " " : part;
        out.key = cap;
        out.code = cap === " " ? "Space" : (cap.length === 1 && /[a-z]/i.test(cap) ? "Key" + cap.toUpperCase() : cap);
        out.keyCode = cap === "Enter" ? 13 : cap === "Escape" ? 27 : cap === "Tab" ? 9 : cap === "Backspace" ? 8
          : cap === "ArrowDown" ? 40 : cap === "ArrowUp" ? 38 : cap === " " ? 32 : cap.toUpperCase().charCodeAt(0);
      }
    });
    return out;
  }

  function dispatchKeyCombo(tgt, comboRaw) {
    const ev = parseKeyCombo(comboRaw);
    const el = tgt || document.activeElement || document.body;
    ["keydown", "keypress", "keyup"].forEach(function (kEv) {
      const init = {
        key: ev.key, code: ev.code, keyCode: ev.keyCode, which: ev.keyCode,
        ctrlKey: ev.ctrlKey, shiftKey: ev.shiftKey, altKey: ev.altKey, metaKey: ev.metaKey,
        bubbles: true, cancelable: true,
      };
      try { el.dispatchEvent(new KeyboardEvent(kEv, init)); } catch (_e1) {}
      try { if (el !== document) document.dispatchEvent(new KeyboardEvent(kEv, init)); } catch (_e2) {}
    });
    return ev;
  }

  function setInputValue(el, v, doSubmit) {
    const isMonacoTarget = (el.classList && (el.classList.contains("monaco-editor") || el.classList.contains("inputarea")))
      || (el.closest && el.closest(".monaco-editor"));
    if (isMonacoTarget && injectCodeIntoMonaco(el, v)) {
      if (doSubmit) dispatchKeyCombo(document.activeElement || el, "ctrl+enter");
      return;
    }
    el.focus();
    try {
      el.dispatchEvent(new InputEvent("beforeinput", { bubbles: true, cancelable: true, inputType: "insertText", data: v }));
    } catch (_bi) {}
    if (el.isContentEditable || el.getAttribute("role") === "textbox") {
      try {
        const sel = window.getSelection();
        const range = document.createRange();
        range.selectNodeContents(el);
        sel.removeAllRanges();
        sel.addRange(range);
        if (!document.execCommand || !document.execCommand("insertText", false, v)) {
          el.textContent = v;
        }
      } catch (_ce) {
        el.textContent = v;
      }
      el.dispatchEvent(new Event("input", { bubbles: true }));
      el.dispatchEvent(new Event("change", { bubbles: true }));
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
        ["keydown", "keypress", "keyup"].forEach(function (kEv) {
          el.dispatchEvent(new KeyboardEvent(kEv, { key: "Enter", code: "Enter", keyCode: 13, which: 13, bubbles: true, cancelable: true }));
        });
      }
    }
  }

  browser.runtime.onMessage.addListener(function (msg) {
    if (!msg || !msg.jarvis_dom_op) return;
    const op = msg.jarvis_dom_op;
    const ref = String(msg.ref || "");
    const text = String(msg.text || "");

    if (op === "snapshot" || op === "get_text") {
      return Promise.resolve(snapshotDom());
    }
    if (op === "click") {
      let cx, cy;
      if (ref.indexOf("xy:") === 0) {
        const pts = ref.slice(3).split(",");
        cx = parseFloat(pts[0]); cy = parseFloat(pts[1]);
      }
      const el = findEl(ref);
      if (!el) return Promise.resolve({ ok: false, error: "Element not found: " + ref, url: location.href });
      firePointerClick(el, cx, cy);
      return new Promise(function (resolve) {
        setTimeout(function () { resolve(snapshotDom()); }, 500);
      });
    }
    if (op === "hover") {
      const el = findEl(ref);
      if (!el) return Promise.resolve({ ok: false, error: "Element not found: " + ref, url: location.href });
      ["pointerover", "mouseover", "pointerenter", "mouseenter"].forEach(function (ev) {
        try { el.dispatchEvent(new MouseEvent(ev, { bubbles: true, cancelable: true, view: window })); } catch (_e) {}
      });
      return new Promise(function (resolve) {
        setTimeout(function () { resolve(snapshotDom()); }, 350);
      });
    }
    if (op === "colab_run") {
      const gate = detectGate();
      if (gate) {
        return Promise.resolve({ ok: false, gate_detected: gate, url: location.href, error: "Colab requires interactive sign-in or CAPTCHA first (" + gate + ")" });
      }
      const code = String(msg.script || text || "");
      function findColabCells() {
        const list = [];
        const seen = new Set();
        collectRoots().forEach(function (root) {
          let found = [];
          try { found = root.querySelectorAll(".cell.code, colab-cell.code, .monaco-editor"); } catch (_e) {}
          for (let i = 0; i < found.length; i++) {
            const c = found[i];
            if (!seen.has(c)) { seen.add(c); list.push(c); }
          }
        });
        return list;
      }
      function executeColabCell(cells) {
        if (!cells.length) {
          return Promise.resolve({ ok: false, url: location.href, error: "No Colab code cells found yet (page still loading or blocked)", snapshot: snapshotDom() });
        }
        let targetIdx = cells.length - 1;
        const mCell = ref.match(/cell:(\d+)/i);
        if (mCell) {
          targetIdx = Math.max(0, Math.min(cells.length - 1, parseInt(mCell[1], 10)));
        } else {
          const foc = cells.findIndex(function (c) { return c.classList && c.classList.contains("focused"); });
          if (foc >= 0) targetIdx = foc;
        }
        const cell = cells[targetIdx];
        const edBox = (cell.classList && cell.classList.contains("monaco-editor"))
          ? cell
          : (cell.querySelector && cell.querySelector(".monaco-editor")) || cell;
        let injected = true;
        if (code) injected = injectCodeIntoMonaco(edBox, code);

        // Locate Colab cell Run button across Shadow DOM or fall back to Ctrl+Enter
        let runBtn = null;
        const cellHost = (cell.closest && cell.closest(".cell, colab-cell")) || cell;
        collectRoots().some(function (root) {
          if (root === document || (cellHost && cellHost.contains && cellHost.contains(root.host || root))) {
            const b = root.querySelector && root.querySelector('colab-run-button, .run-button, [aria-label*="Run cell"], [command="run-focused"]');
            if (b && isVisible(b)) { runBtn = b; return true; }
          }
          return false;
        });
        if (runBtn) {
          firePointerClick(runBtn);
        } else {
          const inp = (edBox && edBox.querySelector && edBox.querySelector("textarea.inputarea")) || document.activeElement || edBox;
          dispatchKeyCombo(inp, "ctrl+enter");
        }

        return new Promise(function (resolve) {
          setTimeout(function () {
            let outText = "";
            let rtText = "";
            try {
              const outs = [];
              collectRoots().forEach(function (root) {
                if (!root.querySelectorAll) return;
                root.querySelectorAll(".output_area, .output_text, .output, colab-static-output-renderer").forEach(function (o) {
                  const t = (o.innerText || o.textContent || "").trim();
                  if (t) outs.push(t);
                });
                root.querySelectorAll('#connect, colab-connect-button, [aria-label*="RAM"], [aria-label*="GPU"]').forEach(function (rb) {
                  const t = (rb.innerText || rb.getAttribute("aria-label") || "").trim();
                  if (t && !rtText) rtText = t;
                });
              });
              outText = outs.join("\n").slice(-2000);
            } catch (_ro) {}
            const snap = snapshotDom();
            snap.ok = true;
            snap.colab_ran = true;
            snap.injected_ok = injected;
            snap.injected_chars = code.length;
            snap.cell_index = targetIdx;
            snap.cell_count = cells.length;
            snap.runtime_status = rtText;
            snap.output_preview = outText;
            resolve(snap);
          }, 1400);
        });
      }

      let cells = findColabCells();
      if (!cells.length) {
        const addBtn = findEl("#toolbar-add-code") || findEl("Add code") || findEl("New notebook") || findEl("+ Code");
        if (addBtn) {
          firePointerClick(addBtn);
          return new Promise(function (resolve) {
            setTimeout(function () { executeColabCell(findColabCells()).then(resolve); }, 900);
          });
        }
      }
      return executeColabCell(cells);
    }
    if (op === "press_key") {
      const keyName = text || ref || "Enter";
      const tgt = (ref && findEl(ref)) || document.activeElement || document.body;
      dispatchKeyCombo(tgt, keyName);
      return new Promise(function (resolve) {
        setTimeout(function () { resolve(snapshotDom()); }, 450);
      });
    }
    if (op === "select_option") {
      const el = findEl(ref);
      if (!el) return Promise.resolve({ ok: false, error: "Select element not found: " + ref, url: location.href });
      if (el.tagName === "SELECT") {
        const q = text.toLowerCase();
        const opt = Array.from(el.options || []).find(function (o) {
          return String(o.value).toLowerCase() === q || String(o.text).toLowerCase().indexOf(q) >= 0;
        });
        if (opt) {
          el.value = opt.value;
          el.dispatchEvent(new Event("input", { bubbles: true }));
          el.dispatchEvent(new Event("change", { bubbles: true }));
        }
      } else {
        firePointerClick(el);
      }
      return new Promise(function (resolve) {
        setTimeout(function () { resolve(snapshotDom()); }, 450);
      });
    }
    if (op === "scroll") {
      const dir = (text || ref || "down").toLowerCase();
      if (dir === "top") window.scrollTo(0, 0);
      else if (dir === "bottom") window.scrollTo(0, document.documentElement ? document.documentElement.scrollHeight : 99999);
      else if (dir === "up") window.scrollBy(0, -Math.round((window.innerHeight || 700) * 0.75));
      else {
        const px = parseInt(dir, 10);
        window.scrollBy(0, !isNaN(px) ? px : Math.round((window.innerHeight || 700) * 0.75));
      }
      return new Promise(function (resolve) {
        setTimeout(function () { resolve(snapshotDom()); }, 300);
      });
    }
    if (op === "type" || op === "submit") {
      const doSub = op === "submit" || text.endsWith("\n");
      const clean = text.replace(/\n$/, "");
      const el = findEl(ref) || document.querySelector('input:not([type="hidden"]),textarea,[contenteditable="true"],[role="textbox"]');
      if (!el) return Promise.resolve({ ok: false, error: "Input element not found: " + ref, url: location.href });
      setInputValue(el, clean, doSub);
      if (!doSub) return Promise.resolve({ ok: true, filled: ref || el.name || el.tagName, url: location.href });
      return new Promise(function (resolve) {
        setTimeout(function () { resolve(snapshotDom()); }, 900);
      });
    }
    if (op === "set_file_input") {
      try {
        const b64 = String(msg.file_base64 || "");
        if (!b64) return Promise.resolve({ ok: false, error: "Missing file_base64 payload" });
        const binStr = atob(b64);
        const bytes = new Uint8Array(binStr.length);
        for (let bi = 0; bi < binStr.length; bi++) bytes[bi] = binStr.charCodeAt(bi);
        const fileObj = new File([bytes], String(msg.file_name || "video.mp4"), {
          type: String(msg.mime_type || "video/mp4"),
          lastModified: Date.now(),
        });
        const dt = new DataTransfer();
        dt.items.add(fileObj);
        let inp = ref ? findEl(ref) : null;
        if (!inp || inp.tagName !== "INPUT" || inp.type !== "file") {
          collectRoots().some(function (root) {
            const cands = root.querySelectorAll ? root.querySelectorAll('input[type="file"]') : [];
            if (cands && cands.length) { inp = cands[0]; return true; }
            return false;
          });
        }
        if (!inp) return Promise.resolve({ ok: false, error: "No <input type=file> found on page" });
        inp.files = dt.files;
        inp.dispatchEvent(new Event("input", { bubbles: true }));
        inp.dispatchEvent(new Event("change", { bubbles: true }));
        return new Promise(function (resolve) {
          setTimeout(function () { resolve({ ok: true, attached: fileObj.name, size: fileObj.size, url: location.href }); }, 400);
        });
      } catch (fe) {
        return Promise.resolve({ ok: false, error: String(fe && fe.message || fe) });
      }
    }
    if (op === "wait_for") {
      const timeoutMs = Math.max(500, Math.min(12000, Number(text) || 5000));
      const t0 = Date.now();
      return new Promise(function (resolve) {
        (function tick() {
          const hit = findEl(ref) || ((document.body && document.body.innerText || "").toLowerCase().indexOf(ref.toLowerCase()) >= 0 ? document.body : null);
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
