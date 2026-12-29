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
    const canvas = document.getElementById("qrBox");
    const ctx = canvas.getContext("2d");
    const size = 21;
    const cell = Math.floor(canvas.width / size);
    ctx.fillStyle = "#ffffff";
    ctx.fillRect(0, 0, canvas.width, canvas.height);
    ctx.fillStyle = "#09030b";

    function drawFinder(r, c) {
      for (let i = 0; i < 7; i++) {
        for (let j = 0; j < 7; j++) {
          const border = i === 0 || i === 6 || j === 0 || j === 6;
          const inner = i >= 2 && i <= 4 && j >= 2 && j <= 4;
          if (border || inner) ctx.fillRect((c + j) * cell, (r + i) * cell, cell, cell);
        }
      }
    }
    drawFinder(0, 0);
    drawFinder(0, size - 7);
    drawFinder(size - 7, 0);

    let hash = 2166136261;
    for (let i = 0; i < payload.length; i++) {
      hash ^= payload.charCodeAt(i);
      hash = Math.imul(hash, 16777619);
    }
    for (let r = 0; r < size; r++) {
      for (let c = 0; c < size; c++) {
        const inFinder = (r < 8 && c < 8) || (r < 8 && c >= size - 8) || (r >= size - 8 && c < 8);
        if (inFinder) continue;
        hash = Math.imul(hash ^ (r * 31 + c), 16777619);
        if ((hash & 1) === 1) ctx.fillRect(c * cell, r * cell, cell, cell);
      }
    }
  }
})();
