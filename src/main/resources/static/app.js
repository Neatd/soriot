"use strict";
/* 소리옷 web UI — plain JS talking to the Spring Boot REST API (/api/**). */

const CATEGORIES = { TOP: "상의", BOTTOM: "하의", OUTER: "아우터", DRESS: "원피스", SHOES: "신발", BAG: "가방", ACC: "액세서리", OTHER: "기타" };
const ICONS = { TOP: "👕", BOTTOM: "👖", OUTER: "🧥", DRESS: "👗", SHOES: "👟", BAG: "👜", ACC: "💍", OTHER: "🧺" };
const SEASONS = { SPRING: "봄", SUMMER: "여름", AUTUMN: "가을", WINTER: "겨울" };
const OCCASIONS = ["출근", "데이트", "하객", "데일리", "캐주얼", "운동", "미니멀"];
const EXAMPLES = ["내일 서울 날씨에 맞춰 출근룩 골라줘", "레드 체크 스커트를 입고 싶은데 어떻게 코디하지?",
  "옷장에 뭘 하나 더 사면 좋을까? 10만원 이하로 찾아줘", "소개팅인데 너무 꾸민 느낌 말고 깔끔하게"];

const state = { token: load("token"), page: "chat", cid: null, closet: [], health: {}, busy: false };
const app = document.getElementById("app");

// ---------------------------------------------------------------- utils
function load(k) { try { return localStorage.getItem(k); } catch { return null; } }
function save(k, v) { try { v == null ? localStorage.removeItem(k) : localStorage.setItem(k, v); } catch { /* storage unavailable */ } }
const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const $ = (sel, root = document) => root.querySelector(sel);
const split = (s) => s.split(/[,，]/).map((x) => x.trim()).filter(Boolean);

function toast(msg) {
  const t = $("#toast"); t.textContent = msg; t.classList.add("show");
  clearTimeout(toast.timer); toast.timer = setTimeout(() => t.classList.remove("show"), 3500);
}

async function api(method, path, body, isForm = false) {
  const headers = {};
  if (state.token) headers.Authorization = "Bearer " + state.token;
  if (body && !isForm) headers["Content-Type"] = "application/json";
  let res;
  try {
    res = await fetch(path, { method, headers, body: isForm ? body : body ? JSON.stringify(body) : undefined });
  } catch { throw new Error("서버에 연결하지 못했습니다."); }
  if (res.status === 401 && !path.startsWith("/api/auth")) { logout(false); throw new Error("로그인이 필요합니다."); }
  const data = res.headers.get("content-type")?.includes("json") ? await res.json() : null;
  if (!res.ok) throw new Error(data?.detail || "요청을 처리하지 못했습니다.");
  return data;
}

async function safe(fn) {
  try { return await fn(); } catch (e) { toast(e.message); return null; }
}

const imageCache = new Map();
async function imageUrl(id) {
  if (!imageCache.has(id)) {
    imageCache.set(id, fetch("/api/images/" + id, { headers: { Authorization: "Bearer " + state.token } })
      .then((r) => (r.ok ? r.blob() : null)).then((b) => (b ? URL.createObjectURL(b) : null)).catch(() => null));
  }
  return imageCache.get(id);
}

function hydrateImages(root) {
  root.querySelectorAll("[data-image]").forEach(async (el) => {
    const url = await imageUrl(el.dataset.image);
    if (url) el.innerHTML = `<img src="${url}" alt="">`;
  });
}

// ---------------------------------------------------------------- components
function garment(item, small = false) {
  return `<div class="garment ${small ? "small" : ""}">
    <div class="thumb" style="background:${esc(item.swatch)}" ${item.imageId ? `data-image="${esc(item.imageId)}"` : ""}>${ICONS[item.category] || "🧺"}</div>
    <div class="title">${esc(item.title)}</div>
    ${small ? "" : `<div class="muted">${esc(CATEGORIES[item.category])}${item.colors?.length ? " · " + esc(item.colors.join("·")) : ""}${item.formality ? " · 격식 " + item.formality + "/5" : ""}</div>`}
  </div>`;
}

function outfitCard(o, i) {
  return `<div class="card outfit">
    <div class="row"><b>${esc(o.title || "코디 " + (i + 1))}</b><span class="badge">규칙 점수 ${o.score}</span></div>
    <div class="items">${o.items.map((it) => garment(it, true)).join("")}</div>
    ${o.reason ? `<div>${esc(o.reason)}</div>` : ""}
    ${(o.warnings || []).slice(0, 3).map((w) => `<div class="warn">⚠️ ${esc(w)}</div>`).join("")}
  </div>`;
}

function weatherBanner(w) {
  if (!w) return "";
  return `<div class="weather">🌤️ <b>${esc(w.city)} ${esc(w.date)}</b> · ${esc(w.summary)} · ${Math.round(w.tempMin)}~${Math.round(w.tempMax)}°C · 강수확률 ${w.rainProbability}%<br>${esc(w.advice)}</div>`;
}

function productsView(products) {
  if (!products?.length) return "";
  return `<div><b>🛍️ 추천 상품</b><div class="products">${products.map((p) => `
    <a class="card product" href="${esc(p.link)}" target="_blank" rel="noopener noreferrer" style="color:inherit;text-decoration:none">
      ${p.image ? `<img src="${esc(p.image)}" alt="" loading="lazy">` : ""}
      <div>${esc(p.title)}</div><div class="muted">${esc(p.merchant)} · ${esc(p.priceText)}</div>
    </a>`).join("")}</div></div>`;
}

function traceView(trace, m) {
  if (!trace?.length) return "";
  const steps = trace.map((t) => {
    if (t.type === "llm") return `<div class="step">🧠 <b>Step ${t.step}</b> LLM 판단 (${t.ms}ms) → <code>${esc(t.calls.join(", ") || "텍스트 응답")}</code></div>${t.thought ? `<div class="muted">${esc(t.thought)}</div>` : ""}`;
    if (t.type === "tool") return `<div class="step">${t.ok ? "🔧" : "❌"} <code>${esc(t.name)}(${esc(JSON.stringify(t.args))})</code> · ${t.ms}ms</div><pre>${esc(t.result)}</pre>`;
    if (t.type === "guardrail") return t.accepted
      ? `<div class="step">🛡️ 가드레일 통과: 모든 코디가 실제 옷장·규칙 검증을 통과</div>`
      : `<div class="step">🛡️ <b>가드레일 거절</b> → 에이전트에게 수정 요청</div>${t.problems.map((p) => `<div class="warn">• ${esc(p)}</div>`).join("")}`;
    return "";
  }).join("");
  return `<details class="trace"><summary>🔎 에이전트 추론 과정 · LLM ${m.llm_calls}회 · 도구 ${m.tool_calls}회 · ${(m.latency_ms / 1000).toFixed(1)}초 · ${(m.total_tokens || 0).toLocaleString()} 토큰</summary>
    ${steps}<div class="muted" style="margin-top:8px">model: ${esc(m.model)} · prompt: ${esc(m.prompt_version)} · 가드레일 수정 ${m.guardrail_repairs}회</div></details>`;
}

function assistantView(d) {
  return `<div class="bubble ai">${weatherBanner(d.weather)}<div class="reply">${esc(d.reply)}</div>
    ${(d.outfits || []).map(outfitCard).join("")}${productsView(d.products)}${traceView(d.trace, d.metrics || {})}</div>`;
}

// ---------------------------------------------------------------- auth
function renderAuth(mode = "login") {
  app.innerHTML = `<div class="auth card">
    <h1>👗 소리옷</h1><p class="muted">내 옷장과 실제 날씨를 아는 AI 스타일리스트 에이전트<br>Kotlin · Spring Boot · Gemini function calling · 가드레일</p>
    <div class="tabs"><button data-mode="login" class="${mode === "login" ? "active" : ""}">로그인</button><button data-mode="register" class="${mode === "register" ? "active" : ""}">회원가입</button></div>
    <form id="authForm"><label>아이디 (영문·숫자 3~40자)</label><input name="username" autocomplete="username" required>
      <label>비밀번호 (10자 이상)</label><input name="password" type="password" autocomplete="${mode === "login" ? "current-password" : "new-password"}" required>
      <div style="margin-top:14px"><button class="primary" style="width:100%">${mode === "login" ? "로그인" : "가입하고 시작하기"}</button></div></form></div>`;
  app.querySelectorAll("[data-mode]").forEach((b) => (b.onclick = () => renderAuth(b.dataset.mode)));
  $("#authForm").onsubmit = async (e) => {
    e.preventDefault();
    const f = new FormData(e.target);
    const res = await safe(() => api("POST", "/api/auth/" + mode, { username: f.get("username"), password: f.get("password") }));
    if (res) { state.token = res.token; save("token", res.token); boot(); }
  };
}

function logout(callApi = true) {
  if (callApi && state.token) api("POST", "/api/auth/logout").catch(() => {});
  state.token = null; state.cid = null; save("token", null); imageCache.clear(); renderAuth();
}

// ---------------------------------------------------------------- shell
async function boot() {
  if (!state.token) return renderAuth();
  state.health = (await safe(() => api("GET", "/api/health"))) || {};
  await refreshCloset();
  if (state.token) render();
}

async function refreshCloset() {
  const res = await safe(() => api("GET", "/api/closet"));
  state.closet = res?.items || [];
}

async function render() {
  const convs = state.page === "chat" ? (await safe(() => api("GET", "/api/conversations"))) || [] : [];
  if (state.page === "chat" && !state.cid) state.cid = convs[0]?.id || (await safe(() => api("POST", "/api/conversations")))?.id;
  const usage = await safe(() => api("GET", "/api/me/usage"));
  const h = state.health;
  app.innerHTML = `<div class="shell"><aside class="side"><div class="brand">👗 소리옷</div>
    <nav>${[["chat", "💬 AI 스타일리스트"], ["closet", "👚 내 옷장"], ["analysis", "🧩 옷장 분석"]]
      .map(([k, l]) => `<button data-page="${k}" class="${state.page === k ? "active" : ""}">${l}</button>`).join("")}</nav>
    ${state.page === "chat" ? `<button id="newConv" style="margin-top:12px">＋ 새 대화</button><div class="convs">${convs.slice(0, 15)
      .map((c) => `<button data-cid="${esc(c.id)}" class="${c.id === state.cid ? "active" : ""}">${esc(c.title)}</button>`).join("")}</div>` : ""}
    <div class="foot"><span>${h.llmEnabled ? "🟢" : "🔴"} AI 에이전트 · ${h.shoppingEnabled ? "🟢" : "⚪"} 상품 검색</span>
      <span>모델: ${esc(h.model || "?")}</span>${usage ? `<span>오늘 AI 사용 ${usage.used}/${usage.limit}회</span>` : ""}
      <button class="ghost" id="logout" style="text-align:left;padding:0">로그아웃</button></div></aside>
    <main id="main"></main></div>`;
  app.querySelectorAll("[data-page]").forEach((b) => (b.onclick = () => { state.page = b.dataset.page; render(); }));
  app.querySelectorAll("[data-cid]").forEach((b) => (b.onclick = () => { state.cid = b.dataset.cid; render(); }));
  $("#newConv")?.addEventListener("click", async () => { const c = await safe(() => api("POST", "/api/conversations")); if (c) { state.cid = c.id; render(); } });
  $("#logout").onclick = () => logout();
  const main = $("#main");
  if (state.page === "chat") await chatPage(main);
  else if (state.page === "closet") closetPage(main);
  else analysisPage(main);
}

function demoButton() {
  return `<div class="card" style="margin-bottom:16px">옷장이 비어 있어요. 데모 옷장(14벌)으로 바로 체험해 보세요. <button class="primary" id="seedDemo">✨ 데모 옷장 불러오기</button></div>`;
}

function bindDemo(root) {
  $("#seedDemo", root)?.addEventListener("click", async () => {
    if (await safe(() => api("POST", "/api/closet/demo"))) { await refreshCloset(); render(); }
  });
}

// ---------------------------------------------------------------- chat page
async function chatPage(main) {
  const history = (await safe(() => api("GET", `/api/conversations/${state.cid}/messages`))) || [];
  main.innerHTML = `<h2>💬 AI 스타일리스트</h2>${state.closet.length ? "" : demoButton()}
    <div class="chat" id="chat">${history.map((m) => (m.role === "user" ? `<div class="bubble user">${esc(m.reply)}</div>` : assistantView(m))).join("")}
    ${history.length ? "" : `<div><div class="muted" style="margin-bottom:8px">이렇게 물어보세요</div><div class="examples">${EXAMPLES.map((e) => `<button data-example="${esc(e)}">${esc(e)}</button>`).join("")}</div></div>`}</div>
    <div class="composer"><form id="composer"><input id="msg" placeholder="예: 이번 주말 부산 여행 코디 추천해줘" autocomplete="off" maxlength="2000"><button class="primary">보내기</button></form></div>`;
  bindDemo(main);
  hydrateImages(main);
  main.querySelectorAll("[data-example]").forEach((b) => (b.onclick = () => send(b.dataset.example)));
  $("#composer").onsubmit = (e) => { e.preventDefault(); const v = $("#msg").value.trim(); if (v) send(v); };
  if (state.pendingPrompt) { const p = state.pendingPrompt; state.pendingPrompt = null; send(p); }
  window.scrollTo(0, document.body.scrollHeight);
}

async function send(text) {
  if (state.busy) return;
  state.busy = true;
  const chat = $("#chat");
  chat.querySelector(".examples")?.parentElement.remove();
  chat.insertAdjacentHTML("beforeend", `<div class="bubble user">${esc(text)}</div><div class="thinking" id="thinking">옷장·날씨를 확인하고 코디를 검증하는 중</div>`);
  $("#msg").value = "";
  window.scrollTo(0, document.body.scrollHeight);
  const data = await safe(() => api("POST", "/api/chat", { message: text, conversationId: state.cid }));
  $("#thinking")?.remove();
  if (data) {
    chat.insertAdjacentHTML("beforeend", assistantView(data)); hydrateImages(chat);
    const active = document.querySelector(".convs button.active");
    if (active && active.textContent === "새 대화") active.textContent = text.slice(0, 30);
  }
  state.busy = false;
  window.scrollTo(0, document.body.scrollHeight);
}

// ---------------------------------------------------------------- closet page
function garmentForm(d = {}) {
  return `<div class="cols">
      <div><label>이름*</label><input name="title" value="${esc(d.title)}" required maxlength="120"></div>
      <div><label>카테고리*</label><select name="category">${Object.entries(CATEGORIES).map(([k, v]) => `<option value="${k}" ${d.category === k ? "selected" : ""}>${v}</option>`).join("")}</select></div>
      <div><label>세부 종류</label><input name="subcategory" value="${esc(d.subcategory)}" placeholder="셔츠, 슬랙스 …"></div>
      <div><label>색상 (쉼표 구분)</label><input name="colors" value="${esc((d.colors || []).join(", "))}"></div>
      <div><label>패턴</label><input name="pattern" value="${esc(d.pattern || "무지")}"></div>
      <div><label>격식 (1 운동복 · 3 출근 · 5 정장)</label><input name="formality" type="number" min="1" max="5" value="${d.formality || 3}"></div>
    </div>
    <label>계절</label><div class="row">${Object.entries(SEASONS).map(([k, v]) => `<label style="margin:0;display:flex;gap:4px;align-items:center;color:var(--ink)"><input type="checkbox" name="seasons" value="${k}" style="width:auto" ${(d.seasons || []).includes(k) ? "checked" : ""}>${v}</label>`).join("")}</div>
    <label>태그 (쉼표 구분)</label><input name="tags" value="${esc((d.tags || []).join(", "))}" placeholder="출근, 데이트, 미니멀">
    <label>설명</label><textarea name="description" rows="2">${esc(d.description)}</textarea>`;
}

function readForm(form, imageId) {
  const f = new FormData(form);
  return { title: f.get("title"), category: f.get("category"), subcategory: f.get("subcategory"), colors: split(f.get("colors")),
    pattern: f.get("pattern"), formality: Number(f.get("formality")) || null, seasons: f.getAll("seasons"), tags: split(f.get("tags")),
    description: f.get("description"), imageId: imageId || null };
}

function closetPage(main) {
  let imageId = null;
  main.innerHTML = `<h2>👚 내 옷장 · ${state.closet.length}벌</h2>${state.closet.length ? "" : demoButton()}
    <details class="card" ${state.closet.length ? "" : "open"} style="margin-bottom:18px"><summary><b>＋ 옷 추가하기</b> <span class="muted">사진을 올리면 AI가 속성을 채워드려요</span></summary>
      <div class="row" style="margin-top:12px"><input type="file" id="photo" accept="image/*" style="width:auto"><button id="autotag" disabled>✨ AI 자동 태깅</button><span id="tagStatus" class="muted"></span></div>
      <div id="preview" style="max-width:140px;margin-top:8px"></div>
      <form id="addForm">${garmentForm()}<div style="margin-top:12px"><button class="primary">저장</button></div></form></details>
    <div class="grid">${state.closet.map((it) => `<div class="card" data-edit="${esc(it.id)}" style="cursor:pointer">${garment(it)}</div>`).join("")}</div>
    <dialog id="editDialog"><form id="editForm" method="dialog"></form></dialog>`;
  bindDemo(main);
  hydrateImages(main);

  $("#photo").onchange = async (e) => {
    const file = e.target.files[0];
    if (!file) return;
    const fd = new FormData(); fd.append("file", file);
    $("#tagStatus").textContent = "업로드 중…";
    const res = await safe(() => api("POST", "/api/images", fd, true));
    $("#tagStatus").textContent = res ? "업로드 완료" : "";
    if (res) { imageId = res.imageId; $("#autotag").disabled = false; $("#preview").innerHTML = `<img src="${URL.createObjectURL(file)}" style="width:100%;border-radius:10px">`; }
  };
  $("#autotag").onclick = async () => {
    $("#autotag").disabled = true; $("#tagStatus").textContent = "Gemini Vision이 사진을 분석하는 중…";
    const draft = await safe(() => api("POST", `/api/images/${imageId}/autotag`));
    $("#autotag").disabled = false;
    if (draft) { $("#addForm").innerHTML = garmentForm(draft) + `<div style="margin-top:12px"><button class="primary">저장</button></div>`; $("#tagStatus").textContent = `AI 제안 완료 (확신도 ${Math.round(draft.confidence * 100)}%) — 확인 후 저장하세요.`; }
    else $("#tagStatus").textContent = "";
  };
  $("#addForm").onsubmit = async (e) => {
    e.preventDefault();
    if (await safe(() => api("POST", "/api/closet/items", readForm(e.target, imageId)))) { toast("저장했어요."); await refreshCloset(); render(); }
  };
  main.querySelectorAll("[data-edit]").forEach((card) => (card.onclick = () => openEdit(state.closet.find((x) => x.id === card.dataset.edit))));
}

function openEdit(item) {
  const dialog = $("#editDialog");
  const form = $("#editForm");
  form.innerHTML = `<h3>✏️ ${esc(item.title)}</h3>${garmentForm(item)}<div class="row" style="margin-top:14px;justify-content:space-between">
    <button type="button" id="del" class="ghost" style="color:#b42318">삭제</button><div class="row"><button type="button" id="cancel">취소</button><button class="primary" id="saveEdit">저장</button></div></div>`;
  $("#cancel").onclick = () => dialog.close();
  $("#del").onclick = async () => {
    if (!confirm(`'${item.title}'을(를) 삭제할까요?`)) return;
    if (await safe(() => api("DELETE", `/api/closet/items/${item.id}`))) { dialog.close(); await refreshCloset(); render(); }
  };
  form.onsubmit = async (e) => {
    e.preventDefault();
    if (await safe(() => api("PUT", `/api/closet/items/${item.id}`, readForm(form, item.imageId)))) { dialog.close(); toast("수정했어요."); await refreshCloset(); render(); }
  };
  dialog.showModal();
}

// ---------------------------------------------------------------- analysis page
function analysisPage(main) {
  if (!state.closet.length) { main.innerHTML = `<h2>🧩 옷장 분석</h2>${demoButton()}`; bindDemo(main); return; }
  const options = state.closet.map((it) => `<option value="${esc(it.id)}">${ICONS[it.category]} ${esc(it.title)}</option>`).join("");
  main.innerHTML = `<h2>🧩 옷장 분석</h2><p class="muted">아래 기능은 LLM 없이 결정적 규칙 엔진으로 동작합니다. 에이전트가 쓰는 바로 그 도구들입니다.</p>
    <div class="card" style="margin-bottom:16px"><h3>⚡ 날씨 반영 빠른 코디</h3>
      <form id="quick" class="cols"><div><label>도시</label><input name="city" value="서울"></div>
        <div><label>날짜</label><select name="day"><option value="0">오늘</option><option value="1">내일</option><option value="2">모레</option></select></div>
        <div><label>원하는 격식 (1~5)</label><input name="formality" type="number" min="1" max="5" value="3"></div>
        <div><label>상황</label><select name="occasion"><option value="">상관없음</option>${OCCASIONS.map((o) => `<option>${o}</option>`).join("")}</select></div>
        <div style="align-self:end"><button class="primary">코디 만들기</button></div></form><div id="quickOut" style="margin-top:12px;display:grid;gap:10px"></div></div>
    <div class="card" style="margin-bottom:16px"><h3>🛒 무엇을 사면 좋을까</h3><div id="gaps" class="muted">계산 중…</div></div>
    <div class="card"><h3>🔗 이 옷과 어울리는 옷</h3><select id="pairTarget">${options}</select><div id="pairOut" style="margin-top:12px;display:grid;gap:10px"></div></div>`;

  $("#quick").onsubmit = async (e) => {
    e.preventDefault();
    const f = new FormData(e.target);
    const out = $("#quickOut"); out.innerHTML = `<div class="thinking">날씨를 조회하는 중</div>`;
    const w = await safe(() => api("GET", `/api/weather?city=${encodeURIComponent(f.get("city"))}&daysAhead=${f.get("day")}`));
    const res = await safe(() => api("POST", "/api/recommend", { temperature: w?.feelsLikeAvg ?? null, occasionTags: f.get("occasion") ? [f.get("occasion")] : [],
      targetFormality: Number(f.get("formality")), count: 3 }));
    out.innerHTML = weatherBanner(w) + (res ? res.outfits.map(outfitCard).join("") + (res.notice ? `<div class="muted">${esc(res.notice)}</div>` : "") : "");
    hydrateImages(out);
  };

  safe(() => api("GET", "/api/closet/gaps")).then((g) => {
    if (!g) return;
    $("#gaps").innerHTML = `<div style="color:var(--ink)">지금 만들 수 있는 완성 코디 (신발 포함, 점수 60+): <b>${g.currentOutfits}개</b></div><div class="muted">${esc(g.method)}</div>
      ${g.suggestions.map((s) => `<div class="row card" style="margin-top:10px;justify-content:space-between"><div><b>${ICONS[s.category]} ${esc(s.title)}</b> → 새 코디 <b>+${s.newOutfits}개</b><div class="muted">어울리는 상황: ${esc(s.tags.join(", "))}</div></div>
        <button data-shop="${esc(s.title)}">상품 찾아보기</button></div>`).join("") || "<div>기본 아이템이 잘 갖춰져 있어요!</div>"}`;
    $("#gaps").querySelectorAll("[data-shop]").forEach((b) => (b.onclick = () => {
      state.pendingPrompt = `${b.dataset.shop} 사려고 해. 내 옷장과 잘 어울리는 상품 찾아줘`; state.page = "chat"; render();
    }));
  });

  const showPairs = async () => {
    const out = $("#pairOut");
    const r = await safe(() => api("GET", `/api/closet/items/${$("#pairTarget").value}/pairings`));
    if (!r) return;
    out.innerHTML = Object.entries(r.bestPartners).map(([cat, ps]) => `<div><b>${CATEGORIES[cat]}</b>: ${ps.map((p) => `${esc(p.title)} (${p.score})`).join(" · ")}</div>`).join("")
      + r.outfits.map(outfitCard).join("");
    hydrateImages(out);
  };
  $("#pairTarget").onchange = showPairs;
  showPairs();
}

boot();
