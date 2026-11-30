const $ = (s) => document.querySelector(s);
const pairing = window.location.hash.slice(1);
const submitButton = $("#submitBtn");
let savedServer = "";
let hasToken = false;
let hasPassword = false;
let sessionReady = false;

function toast(text) {
  const el = $("#toast");
  el.textContent = text;
  el.classList.add("show");
  window.setTimeout(() => el.classList.remove("show"), 2000);
}

function setStatus(text, kind = "") {
  const el = $("#statusMsg");
  el.textContent = text;
  el.className = "openlist-status" + (kind ? " " + kind : "");
}

function updateCredentialHints() {
  const sameServer = $("#server").value.trim().replace(/\/+$/, "") === savedServer;
  $("#tokenHint").textContent = sameServer && hasToken ? "（已保存，留空保持不变）" : "";
  $("#passwordHint").textContent = sameServer && hasPassword ? "（已保存，留空保持不变）" : "";
}

async function request(path, payload) {
  const res = await fetch(path, {
    method: "POST",
    cache: "no-store",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ ...payload, pairing })
  });
  const data = await res.json();
  if (res.status === 403) sessionReady = false;
  if (!res.ok || data.ok === false) throw new Error(data.error || "配置失败");
  return data;
}

async function loadExisting() {
  if (!/^[a-f0-9]{32}$/.test(pairing)) {
    setStatus("请在电视上打开网盘配置二维码并扫码", "err");
    return;
  }
  try {
    const data = await request("/api/v1/openlist/session");
    savedServer = data.server || "";
    hasToken = data.hasToken;
    hasPassword = data.hasPassword;
    $("#server").value = savedServer;
    $("#root").value = data.root || "/";
    updateCredentialHints();
    sessionReady = true;
    submitButton.disabled = false;
  } catch (err) {
    setStatus(err.message || "读取配置失败，请重新扫码", "err");
  }
}

$("#server").addEventListener("input", updateCredentialHints);
$("#openlistForm").addEventListener("submit", async (e) => {
  e.preventDefault();
  if (!sessionReady) return;
  const payload = {
    server: $("#server").value.trim(),
    root: $("#root").value.trim() || "/"
  };
  const token = $("#token").value.trim();
  const password = $("#password").value;
  if (token) payload.token = token;
  if (password) payload.password = password;

  submitButton.disabled = true;
  submitButton.textContent = "正在连接测试…";
  setStatus("正在通知电视连接 OpenList…");
  try {
    const data = await request("/api/v1/openlist", payload);
    sessionReady = false;
    window.history.replaceState(null, "", window.location.pathname);
    $("#token").value = "";
    $("#password").value = "";
    setStatus(data.message || "已保存并连接", "ok");
    toast("配置成功，电视端已开始扫描网盘");
  } catch (err) {
    setStatus(err.message || "连接失败", "err");
    toast(err.message || "连接失败");
  } finally {
    submitButton.disabled = !sessionReady;
    submitButton.textContent = "连接并保存";
  }
});

loadExisting();
