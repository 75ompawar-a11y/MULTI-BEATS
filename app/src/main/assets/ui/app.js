(function () {
  const n = window.MultiBeatNative || null;
  let name = "", poll = null, rt = null, locked = false, sos = false, lastTap = 0;
  const $ = id => document.getElementById(id);
  const show = id => ["homeView","streamerView","receiverView"].forEach(v => $(v).classList.toggle("hidden", v !== id));
  const esc = s => String(s).replace(/[&<>"']/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));

  setTimeout(() => {
    $("splash").classList.add("out");
    if (n) try { name = JSON.parse(n.getInitialState()).userName || ""; } catch (e) {}
    if (!name) $("nameModal").classList.remove("hidden");
    else { $("userBadge").textContent = name; show("homeView"); }
    const rx = $("receiverView");
    rx.addEventListener("touchstart", reveal, { passive: true });
    rx.addEventListener("click", reveal);
  }, 2400);

  window.finishSetup = function () {
    name = $("nameInput").value.trim() || "User";
    $("userBadge").textContent = name;
    $("nameModal").classList.add("hidden");
    if (n) { n.saveUserName(name); n.setupStartupPermissions && n.setupStartupPermissions(); }
    show("homeView");
  };

  window.openStreamer = function () {
    show("streamerView");
    $("qrStatus").textContent = "Starting hotspot automatically...";
    if (n) { n.setKeepScreenOn && n.setKeepScreenOn(true); n.startHostMode(); }
    if (poll) clearInterval(poll);
    poll = setInterval(refresh, 1000);
  };

  window.openReceiver = function () {
    show("receiverView");
    locked = false;
    $("lockOverlay").classList.add("hidden");
    if (n) { n.setKeepScreenOn && n.setKeepScreenOn(true); n.startSoundboxMode(); }
    reveal();
  };

  window.goHome = function () {
    if (poll) { clearInterval(poll); poll = null; }
    sos = false; $("sosBtn").classList.remove("active");
    if (n && n.stopSession) n.stopSession();
    show("homeView");
  };

  function reveal() {
    if (locked) return;
    $("rxBackBtn").classList.add("show"); $("rxControls").classList.add("show");
    if (rt) clearTimeout(rt);
    rt = setTimeout(() => { $("rxBackBtn").classList.remove("show"); $("rxControls").classList.remove("show"); }, 4000);
  }

  window.rxBackClick = e => { e.stopPropagation(); if ($("rxBackBtn").classList.contains("show") && !locked) goHome(); };
  window.toggleRxLock = e => { e.stopPropagation(); locked = true; $("rxBackBtn").classList.remove("show"); $("rxControls").classList.remove("show"); $("lockOverlay").classList.remove("hidden"); };
  window.handleLockedTap = e => { e.stopPropagation(); const now = Date.now(); if (now - lastTap < 420) { locked = false; $("lockOverlay").classList.add("hidden"); reveal(); } lastTap = now; };
  window.toggleSos = e => { e.stopPropagation(); sos = !sos; $("sosBtn").classList.toggle("active", sos); if (n && n.setSosLight) n.setSosLight(sos); reveal(); };

  window.onRoleStarted = r => { if (r === "soundbox") $("rxStatus").textContent = "LIVE • SYNCED SOUNDBOX"; };
  window.onHotspotInfo = info => {
    $("qrStatus").textContent = "Receivers scan QR to connect";
    if (!n || !n.generateQrDataUrl || !info.qr) return;
    const u = n.generateQrDataUrl(info.qr);
    if (!u) return;
    const c = $("qrBox"), ctx = c.getContext("2d"), img = new Image();
    img.onload = () => { ctx.fillStyle = "#fff"; ctx.fillRect(0,0,c.width,c.height); ctx.imageSmoothingEnabled = false; ctx.drawImage(img,0,0,c.width,c.height); };
    img.src = u;
  };
  window.onHotspotError = msg => { $("qrStatus").textContent = msg || "Enable Hotspot / Location permission"; };

  function refresh() {
    if (!n) return;
    try {
      const s = JSON.parse(n.getDevicesSnapshot());
      draw("availList", "availCount", s.available || [], false);
      draw("connList", "connCount", s.connected || [], true);
    } catch (e) {}
  }
  function draw(id, cid, list, conn) {
    $(cid).textContent = String(list.length);
    const el = $(id);
    if (!list.length) { el.className = "empty-note"; el.textContent = conn ? "No receivers connected." : "Waiting for receivers..."; return; }
    el.className = "";
    el.innerHTML = list.map(d => `<div class="device-row"><div><div class="device-name">${esc(d.name)}</div><div class="device-meta">${conn ? (d.rttMs||0)+" ms lag" : "Tap to connect"}</div></div><button class="btn ${conn?"btn-danger":"btn-primary"}" onclick="${conn?"rm":"ok"}('${d.id}')">${conn?"REMOVE":"CONNECT"}</button></div>`).join("");
  }
  window.ok = id => { if (n) n.approveDevice(id); setTimeout(refresh, 180); };
  window.rm = id => { if (n) n.removeDevice(id); setTimeout(refresh, 180); };
})();
