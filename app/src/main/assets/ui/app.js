(function () {
  const native = window.MultiBeatNative || null;
  let currentName = "";

  // Dismiss slow-mo splash after animation finishes
  setTimeout(() => {
    document.getElementById("splash").classList.add("hidden");
    initApp();
  }, 3700);

  function initApp() {
    if (native) {
      try {
        const state = JSON.parse(native.getInitialState());
        currentName = state.userName || "";
        if (state.isRunning) {
          document.getElementById("roleBadge").textContent =
            state.isHost ? "LIVE • HOST / ADMIN" : "LIVE • SOUNDBOX";
        }
      } catch (e) {}
    }
    if (!currentName) {
      document.getElementById("nameModal").classList.remove("hidden");
    } else {
      document.getElementById("userBadge").textContent = currentName;
    }
    setInterval(refreshDevices, 1200);
  }

  window.saveFirstName = function () {
    const val = document.getElementById("nameInput").value.trim() || "Student";
    currentName = val;
    document.getElementById("userBadge").textContent = val;
    document.getElementById("nameModal").classList.add("hidden");
    if (native) native.saveUserName(val);
  };

  window.startHost = function () {
    document.getElementById("qrCard").style.display = "block";
    document.getElementById("roleBadge").textContent = "HOST • BROADCASTING LIVE";
    if (native) native.startHostMode();
    else renderMatrixPreview("WIFI:T:WPA;S:MULTI-BEAT-DEMO;P:hostel2026;;");
  };

  window.startSoundbox = function () {
    document.getElementById("qrCard").style.display = "none";
    document.getElementById("roleBadge").textContent = "SOUNDBOX • AUTO-SYNCING";
    if (native) native.startSoundboxMode();
  };

  window.setPlay = function (enabled) {
    if (native) native.setPlayEnabled(enabled);
    document.getElementById("roleBadge").textContent = enabled
      ? "LIVE • SYNCED & PLAYING"
      : "CONNECTED • MUTED BREAK";
  };

  window.enableDnd = function () {
    if (native) native.toggleDndShield(true);
  };

  window.onRoleStarted = function (role) {
    document.getElementById("roleBadge").textContent =
      role === "host" ? "LIVE • HOST / ADMIN" : "LIVE • SOUNDBOX";
  };

  window.onHotspotInfo = function (info) {
    document.getElementById("qrCard").style.display = "block";
    document.getElementById("hotspotCreds").textContent =
      "SSID: " + info.ssid + "  |  PASS: " + (info.password || "(open)");
    renderMatrixPreview(info.qr);
  };

  window.onHotspotError = function (reason) {
    document.getElementById("hotspotCreds").textContent = reason;
  };

  function refreshDevices() {
    if (!native) return;
    try {
      const snap = JSON.parse(native.getDevicesSnapshot());
      renderList("availList", "availCount", snap.available || [], false);
      renderList("connList", "connCount", snap.connected || [], true);
    } catch (e) {}
  }

  function renderList(elId, countId, list, isConnected) {
    const el = document.getElementById(elId);
    document.getElementById(countId).textContent = String(list.length);
    if (!list.length) {
      el.className = "empty-note";
      el.textContent = isConnected
        ? "No soundboxes connected yet."
        : "Waiting for nearby hotspot devices...";
      return;
    }
    el.className = "";
    el.innerHTML = list.map((d) => {
      const btn = isConnected
        ? `<button class="btn btn-danger" onclick="removeDev('${d.id}')">REMOVE</button>`
        : `<button class="btn btn-primary" style="padding:7px 12px;font-size:0.74rem;" onclick="approveDev('${d.id}')">CONNECT</button>`;
      const meta = isConnected
        ? `${d.ip} • Lag: ${d.rttMs || 0} ms${d.muted ? " • Muted" : ""}`
        : `${d.ip} • Tap to approve`;
      return `<div class="device-row">
                <div>
                  <div class="device-name">${escapeHtml(d.name)}</div>
                  <div class="device-meta">${escapeHtml(meta)}</div>
                </div>
                ${btn}
              </div>`;
    }).join("");
  }

  window.approveDev = function (id) {
    if (native) native.approveDevice(id);
    setTimeout(refreshDevices, 200);
  };

  window.removeDev = function (id) {
    if (native) native.removeDevice(id);
    setTimeout(refreshDevices, 200);
  };

  function escapeHtml(s) {
    return String(s).replace(/[&<>"']/g, (c) => ({
      "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"
    }[c]));
  }

  // Deterministic offline visual QR pattern fallback (replace with ZXing matrix for camera-scan production builds)
  function renderMatrixPreview(payload) {
    const c = document.getElementById("qrBox"), ctx = c.getContext("2d");
    if (native && typeof native.generateQrDataUrl === "function") {
      const u = native.generateQrDataUrl(payload);
      if (u) { const img = new Image(); img.onload = () => { ctx.fillStyle = "#fff"; ctx.fillRect(0, 0, c.width, c.height); ctx.imageSmoothingEnabled = false; ctx.drawImage(img, 0, 0, c.width, c.height); }; img.src = u; return; }
    }
    ctx.fillStyle = "#180a22"; ctx.fillRect(0, 0, c.width, c.height);
    ctx.fillStyle = "#ff8fab"; ctx.font = "12px sans-serif"; ctx.textAlign = "center";
    ctx.fillText("QR needs Android app", c.width / 2, c.height / 2);
  }
})();
