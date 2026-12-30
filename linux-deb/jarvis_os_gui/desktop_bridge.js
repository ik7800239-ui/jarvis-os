/* JarvisOS Desktop Bridge Shim (1:1 Android WebView JarvisBridge Parity over Loopback HTTP + SSE) */
(function () {
  "use strict";

  const ASYNC_OR_VOID_METHODS = new Set([
    "switchThreadModel",
    "clearProviderQuarantine",
    "switchAgent",
    "saveAgentToken",
    "sendPromptAsync",
    "sendPromptWithAttachmentsAsync",
    "launchCameraCapture",
    "launchPhotoPicker",
    "launchVideoPicker",
    "launchDocumentPicker",
    "openInExternalBrowser",
    "installGitToolAsync",
    "stopGeneration",
    "saveProviderKeys",
    "testProviderAsync",
    "loadModelsAsync",
    "probeAndPruneAllAsync",
    "verifyProviderKeysAsync",
    "verifyAllProviderKeysAsync",
    "saveSetting",
    "savePlatformToken",
    "toggleMcpServer",
    "saveMcpToken",
    "probeMcpAsync",
    "connectMcpAuthAsync",
    "searchLiveMcpRegistryAsync",
    "syncAntigemMcpAsync",
    "syncLocalDeviceVaultAsync",
    "saveNote",
    "requestAllFilesAccess",
    "runCliViaBridgeAsync",
    "startPtySessionAsync",
    "sendPtySignal",
    "resizePty",
    "closePtySession",
    "connectTermuxAsync",
    "wakeAndSyncBridgeAsync",
    "startAntigravityEngineAsync",
    "importAntigemChatsAsync",
    "startGithubDeviceAuthAsync",
    "checkAgyUpdateAsync",
    "getAgyStatusAsync",
    "startAgyLoginAsync",
    "getAgyLoginStatusAsync",
    "submitAgyCodeAsync",
    "switchAgyAccountAsync",
    "snapshotAgyAccountAsync",
    "deleteAgyAccountAsync",
    "syncFromTermuxDaemonAsync",
    "showEmbeddedBrowser",
    "installBrowserExtensionAsync",
    "openOAuthUrl",
    "openExternalAuthUrl",
    "regenerateTurnAsync",
    "speakText",
    "stopSpeaking",
    "downloadOfflineVoicePack",
    "copyText",
    "startVoiceListen",
    "toggleFloatingOverlay",
    "openAccessibilitySettings",
    "runTerminalAsync",
    "probeTerminalCapsAsync",
    "openTerminalAppPkg",
    "watchRewardedAd",
    "showInterstitialAd",
    "triggerNaturalAdBreak",
    "triggerAdPlacement",
    "launchAdInspector",
    "toggleAdsTestSuite",
    "reloadAds",
    "saveSponsorAdUrl",
    "copyAdsGaid",
    "openJarvisAiApp",
    "requestIgnoreBatteryOptimization",
    "openMediaOrFile",
    "shareMediaOrFile",
    "removeVideoWatermarkAsync",
    "installInstaRepoAsync",
    "saveInstagramAuthAsync",
    "generateVideoForChatAsync",
    "generateSocialBatchAsync",
    "triggerSocialUploadNowAsync",
    "runDueSocialPostsAsync",
    "deleteSocialPost",
    "clearSocialQueue",
    "saveSocialScheduleSettings",
    "regenerateSocialVideoAsync",
    "openProviderBrowserSignIn",
    "installAgyNativeAsync",
    "launchHybridSetupAsync",
    "openMiniApp",
    "openYoutubeStudioBrowser",
    "cloudEmailLoginAsync",
    "cloudSyncNowAsync",
    "runSwarmTaskAsync",
    "talkSwarmAgentAsync"
  ]);

  function _postSync(fn, args) {
    try {
      const xhr = new XMLHttpRequest();
      xhr.open("POST", "/api/bridge", false);
      xhr.setRequestHeader("Content-Type", "application/json; charset=utf-8");
      xhr.send(JSON.stringify({ method: fn, args: args }));
      if (xhr.status >= 200 && xhr.status < 300) {
        const parsed = JSON.parse(xhr.responseText || "{}");
        return parsed.result;
      }
    } catch (_err) {
      // Ignore transient loopback errors
    }
    return null;
  }

  function _postAsync(fn, args) {
    try {
      fetch("/api/bridge", {
        method: "POST",
        headers: { "Content-Type": "application/json; charset=utf-8" },
        body: JSON.stringify({ method: fn, args: args }),
        keepalive: true
      }).catch(function () {});
    } catch (_err) {}
    return undefined;
  }

  const baseBridge = {};
  const ALL_KNOWN_METHODS = Array.from(ASYNC_OR_VOID_METHODS).concat([
    "bootstrap",
    "listThreads",
    "createThread",
    "getMessages",
    "forkThread",
    "browserExec",
    "saveBrowserSessionCookies",
    "listBrowserSavedSites",
    "clearBrowserSiteCookies",
    "listBrowserExtensionsJson",
    "toggleBrowserExtension",
    "getBrowserConsoleLogs",
    "enqueueMessage",
    "listQueue",
    "popNextQueued",
    "promoteQueued",
    "removeQueued",
    "clearQueue",
    "searchCatalog",
    "searchMcpCatalog",
    "getProviderModels",
    "removeProviderKey",
    "addCustomProvider",
    "deleteProvider",
    "addCustomMcp",
    "disconnectMcp",
    "cloneMcpAccount",
    "saveMemory",
    "deleteMemory",
    "searchMemories",
    "backupMemoriesToSdcard",
    "restoreMemoriesFromSdcard",
    "restoreCheckpoint",
    "listSavedAccounts",
    "upsertSavedAccount",
    "switchSavedAccount",
    "signOutSavedAccount",
    "deleteSavedAccount",
    "saveSkill",
    "deleteSkill",
    "saveSlashCommand",
    "deleteSlashCommand",
    "getPermissionStatus",
    "startGooglePkceExternalAuth",
    "startJarvisAiGoogleSignIn",
    "syncGoogleFromCompanion",
    "sendPtyInput",
    "wakeTermuxServeIntent",
    "getAntigemSessionsJson",
    "runTerminalCmd",
    "manageTerminalTask",
    "listFiles",
    "readFileText",
    "saveFileText",
    "getAdsStatusJson",
    "openSponsorAd",
    "isCompanionJarvisInstalled",
    "isBatteryOptimizationIgnored",
    "getRuntimeStateJson",
    "getFileContentUri",
    "exportArtifactToDownloads",
    "removeVideoWatermarkAsync",
    "setVoiceConfig",
    "getOfflineVoiceStatus",
    "shareChatExport",
    "getSocialStateJson",
    "editSocialPost",
    "bulkUpdateSocialPosts",
    "spreadSocialDraftsDaily",
    "syncBrowserProviderCookies",
    "getHotGateStatus",
    "hotGateAction",
    "searchSkillsCatalog",
    "activateCatalogSkill",
    "getCloudAuthStatusJson"
  ]);

  ALL_KNOWN_METHODS.forEach(function (name) {
    baseBridge[name] = function () {
      const args = Array.prototype.slice.call(arguments);
      if (ASYNC_OR_VOID_METHODS.has(name)) {
        return _postAsync(name, args);
      }
      return _postSync(name, args);
    };
  });

  window.JarvisBridge = typeof Proxy === "function"
    ? new Proxy(baseBridge, {
        get: function (target, prop) {
          if (prop in target) return target[prop];
          if (typeof prop === "string") {
            return function () {
              const args = Array.prototype.slice.call(arguments);
              return prop.endsWith("Async") ? _postAsync(prop, args) : _postSync(prop, args);
            };
          }
          return undefined;
        }
      })
    : baseBridge;

  // Real-time Server-Sent Events stream for all 34 window.on* callbacks
  function connectEvents() {
    if (typeof EventSource === "undefined") return;
    const es = new EventSource("/api/desktop/events");
    es.addEventListener("bridge_callback", function (evt) {
      try {
        const msg = JSON.parse(evt.data || "{}");
        const fn = msg.fn;
        const args = Array.isArray(msg.args) ? msg.args : [];
        if (fn === "_desktopToast" && typeof window.showToast === "function") {
          window.showToast(String(args[0] || ""));
          return;
        }
        if (fn === "_desktopCopy" && navigator.clipboard && navigator.clipboard.writeText) {
          navigator.clipboard.writeText(String(args[0] || "")).catch(function () {});
          return;
        }
        if (fn && typeof window[fn] === "function") {
          window[fn].apply(window, args);
        }
      } catch (_err) {}
    });
    es.onerror = function () {
      es.close();
      setTimeout(connectEvents, 1200);
    };
  }
  connectEvents();

  // Desktop UI polish: thin cosmic scrollbars, mouse pet drag, and file drop attachment
  window.addEventListener("DOMContentLoaded", function () {
    const st = document.createElement("style");
    st.textContent = [
      "::-webkit-scrollbar { width: 6px; height: 6px; }",
      "::-webkit-scrollbar-track { background: rgba(11, 16, 32, 0.45); }",
      "::-webkit-scrollbar-thumb { background: rgba(148, 163, 184, 0.28); border-radius: 6px; }",
      "::-webkit-scrollbar-thumb:hover { background: rgba(99, 102, 241, 0.55); }",
      "button, .s-row, .sess-item, .file-row, .pill, .add-card { cursor: pointer; }"
    ].join("\n");
    document.head.appendChild(st);

    // Enable mouse dragging on floating pet canvas (touch already handled by index.html)
    const petCanvas = document.getElementById("inAppPetCanvas");
    if (petCanvas) {
      let dragging = false;
      let moved = false;
      petCanvas.addEventListener("mousedown", function () {
        dragging = true;
        moved = false;
      });
      window.addEventListener("mousemove", function (e) {
        if (!dragging) return;
        moved = true;
        petCanvas.style.left = (e.clientX - 36) + "px";
        petCanvas.style.top = (e.clientY - 36) + "px";
        petCanvas.style.right = "auto";
        petCanvas.style.bottom = "auto";
      });
      window.addEventListener("mouseup", function () {
        dragging = false;
      });
      petCanvas.addEventListener("click", function (e) {
        if (moved) {
          e.stopImmediatePropagation();
          moved = false;
        }
      }, true);
    }

    // Enable drag-and-drop files onto composer/chat area on Linux desktop
    const composer = document.querySelector(".composer-box") || document.body;
    composer.addEventListener("dragover", function (e) {
      e.preventDefault();
    });
    composer.addEventListener("drop", function (e) {
      if (!e.dataTransfer || !e.dataTransfer.files || !e.dataTransfer.files.length) return;
      e.preventDefault();
      Array.from(e.dataTransfer.files).slice(0, 6).forEach(function (file) {
        const reader = new FileReader();
        reader.onload = function () {
          const isImg = (file.type || "").startsWith("image/");
          const isVid = (file.type || "").startsWith("video/");
          const rawB64 = typeof reader.result === "string" && reader.result.indexOf(",") >= 0
            ? reader.result.split(",")[1]
            : "";
          fetch("/api/desktop/upload-attachment", {
            method: "POST",
            headers: { "Content-Type": "application/json" },
            body: JSON.stringify({
              name: file.name,
              kind: isImg ? "image" : (isVid ? "video" : "file"),
              size: file.size || 0,
              base64: rawB64
            })
          }).catch(function () {});
        };
        if (file.size <= 20 * 1024 * 1024) {
          reader.readAsDataURL(file);
        } else if (typeof window.onChatAttachmentAdded === "function") {
          window.onChatAttachmentAdded({ ok: true, kind: "file", name: file.name, path: file.name, size: file.size || 0 });
        }
      });
    });
  });
})();
