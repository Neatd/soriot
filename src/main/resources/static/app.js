"use strict";
/* soriot web UI: plain JS on top of the Spring Boot REST API (/api/**). Garment drawings come from art.js. */

const CATEGORIES = { TOP: "상의", BOTTOM: "하의", OUTER: "아우터", DRESS: "원피스", SHOES: "신발", BAG: "가방", ACC: "액세서리", OTHER: "기타" };
const SEASONS = { SPRING: "봄", SUMMER: "여름", AUTUMN: "가을", WINTER: "겨울" };
const OCCASIONS = ["출근", "데이트", "하객", "데일리", "캐주얼", "운동", "여행"];
const STARTERS = ["내일 출근할 때 뭐 입을까?", "레드 체크 스커트는 어떻게 입지?", "옷장에 뭘 하나 더 사면 좋을까?", "소개팅인데 깔끔하게 입고 싶어"];
const ICON = {
  up: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M7 11v9H4v-9h3Zm0 0 4-8c1.7 0 3 1.3 3 3v3h5a2 2 0 0 1 2 2.3l-1.2 7A2 2 0 0 1 17.8 20H7"/></svg>',
  down: '<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M17 13V4h3v9h-3Zm0 0-4 8c-1.7 0-3-1.3-3-3v-3H5a2 2 0 0 1-2-2.3l1.2-7A2 2 0 0 1 6.2 4H17"/></svg>',
};

const state = { token: load("token"), page: "chat", cid: null, closet: [], health: {}, busy: false, filter: "ALL", pendingPrompt: null };
const app = document.getElementById("app");

// ---------------------------------------------------------------- utils
function load(k) { try { return localStorage.getItem(k); } catch { return null; } }
function save(k, v) { try { v == null ? localStorage.removeItem(k) : localStorage.setItem(k, v); } catch { /* storage unavailable */ } }
const esc = (s) => String(s ?? "").replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));
const $ = (sel, root = document) => root.querySelector(sel);
const split = (s) => String(s || "").split(/[,，]/).map((x) => x.trim()).filter(Boolean);
const won = (n) => (n == null ? "" : `${Math.round(n).toLocaleString("ko-KR")}원`);

function toast(msg) {
  const t = $("#toast"); t.textContent = msg; t.classList.add("show");
  clearTimeout(toast.timer); toast.timer = setTimeout(() => t.classList.remove("show"), 3200);
}

async function api(method, path, body, isForm = false) {
  const headers = {};
  if (state.token) headers.Authorization = "Bearer " + state.token;
  if (body && !isForm) headers["Content-Type"] = "application/json";
  let res;
  try {
    res = await fetch(path, { method, headers, body: isForm ? body : body ? JSON.stringify(body) : undefined });
  } catch { throw new Error("서버에 연결하지 못했습니다. 잠시 후 다시 시도해 주세요."); }
  if (res.status === 401 && !path.startsWith("/api/auth")) { logout(false); throw new Error("다시 로그인해 주세요."); }
  const data = res.headers.get("content-type")?.includes("json") ? await res.json() : null;
  if (!res.ok) throw new Error(data?.detail || "요청을 처리하지 못했습니다.");
  return data;
}

async function safe(fn) { try { return await fn(); } catch (e) { toast(e.message); return null; } }

const imageCache = new Map();
function imageUrl(id) {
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
function visual(item) {
  return `<div class="visual" ${item.imageId ? `data-image="${esc(item.imageId)}"` : ""}>${GarmentArt.svg(item)}</div>`;
}

function tile(item, compact = false) {
  const meta = [CATEGORIES[item.category], (item.colors || []).join(", ")].filter(Boolean).join(" / ");
  return `<figure class="tile ${compact ? "compact" : ""}">${visual(item)}
    <figcaption>${esc(item.title)}${compact ? "" : `<span class="meta">${esc(meta)}</span>`}</figcaption></figure>`;
}

function lookCard(o, i, withFeedback = true) {
  const ids = esc((o.itemIds || []).join(","));
  return `<article class="look">
    <div class="board">${o.items.map((it) => tile(it, true)).join("")}</div>
    <h3>${esc(o.title || `코디 ${i + 1}`)}<span class="score" title="색 조화·계절·기온·격식 규칙 점수">${o.score}점</span></h3>
    ${o.reason ? `<p class="why">${esc(o.reason)}</p>` : ""}
    ${(o.warnings || []).slice(0, 2).map((w) => `<p class="warn">${esc(w)}</p>`).join("")}
    ${withFeedback ? `<div class="actions"><span class="muted">이 코디는 어떤가요?</span>
      <button class="icon-btn" data-fb="1" data-ids="${ids}">${ICON.up}좋아요</button>
      <button class="icon-btn" data-fb="-1" data-ids="${ids}">${ICON.down}별로예요</button></div>` : ""}
  </article>`;
}

function weatherLine(w) {
  if (!w) return "";
  const [, m, d] = String(w.date).split("-").map(Number);
  return `<div class="weather-line"><span><strong>${esc(w.city)}</strong> ${m && d ? `${m}월 ${d}일` : esc(w.date)}</span>
    <span>${esc(w.summary)}, ${Math.round(w.tempMin)}~${Math.round(w.tempMax)}°C</span><span>강수확률 ${w.rainProbability}%</span></div>`;
}

function productsView(products) {
  if (!products?.length) return "";
  return `<div class="products">${products.map((p) => `
    <a class="product" href="${esc(p.link)}" target="_blank" rel="noopener noreferrer">
      ${p.image ? `<img src="${esc(p.image)}" alt="" loading="lazy">` : `<div class="visual"></div>`}
      <p class="name">${esc(p.title)}</p><p class="price">${esc(p.priceText)}</p><p class="muted">${esc(p.merchant)}</p>
    </a>`).join("")}</div>`;
}

function processView(trace, m) {
  if (!trace?.length) return "";
  const steps = trace.map((t) => {
    if (t.type === "llm") return `<div class="step">판단 ${t.step}: <b>${esc(t.calls.join(", ") || "답변 작성")}</b> <span>(${t.ms}ms)</span></div>`;
    if (t.type === "tool") return `<div class="step">${t.ok ? "도구 실행" : "도구 오류"}: <b>${esc(t.name)}</b> <span>(${t.ms}ms)</span><pre>${esc(JSON.stringify(t.args))}\n${esc(t.result)}</pre></div>`;
    if (t.type === "fallback") {
      return `<div class="step"><b>규칙 엔진으로 답변</b>: ${t.cause === "QUOTA" ? "오늘 AI 사용 횟수를 모두 써서" : "AI 연결이 원활하지 않아"} AI 없이 같은 코디 엔진으로 골랐어요.${t.occasion ? ` 상황: ${esc(t.occasion)}.` : ""}</div>`;
    }
    if (t.type === "guardrail") {
      if (t.accepted) return `<div class="step"><b>검증 통과</b>: 모든 코디가 실제 옷장과 규칙 검사를 통과했어요.</div>`;
      const notes = [...(t.problems || []), ...(t.quality || [])];
      return `<div class="step"><b>${t.problems?.length ? "검증 실패, 다시 작성" : "품질 점검 의견 전달"}</b>${notes.map((p) => `<br>${esc(p)}`).join("")}</div>`;
    }
    return "";
  }).join("");
  return `<details class="process"><summary>답변 과정 보기 (${m.mode === "rules-fallback" ? "규칙 엔진" : `${(m.latency_ms / 1000).toFixed(1)}초, 도구 ${m.tool_calls}회`})</summary>
    <div class="steps">${steps}<div class="step">모델 ${esc(m.model)}${m.route ? ` (${m.route === "LIGHT" ? "가벼운 질문용" : "기본"} 경로)` : ""}, 프롬프트 ${esc(m.prompt_version)}, 토큰 ${(m.total_tokens || 0).toLocaleString()}</div></div></details>`;
}

function aiMessage(d) {
  return `<div class="msg-ai">${weatherLine(d.weather)}<p class="reply">${esc(d.reply)}</p>
    ${(d.outfits || []).map((o, i) => lookCard(o, i)).join("")}${productsView(d.products)}${processView(d.trace, d.metrics || {})}</div>`;
}

document.addEventListener("click", async (e) => {
  const b = e.target.closest("[data-fb]");
  if (!b) return;
  const ok = await safe(() => api("POST", "/api/feedback", { itemIds: b.dataset.ids.split(","), rating: Number(b.dataset.fb) }));
  if (!ok) return;
  b.parentElement.querySelectorAll("[data-fb]").forEach((x) => { x.disabled = true; });
  b.classList.add("chosen");
  toast(b.dataset.fb === "1" ? "좋아하는 코디로 기억할게요." : "다음 추천에서는 이 조합을 빼 둘게요.");
});

// ---------------------------------------------------------------- auth
function renderAuth(mode = "login") {
  const sample = [
    { title: "화이트 셔츠", category: "TOP", subcategory: "셔츠", swatch: "#f5f5f2" },
    { title: "베이지 슬랙스", category: "BOTTOM", subcategory: "슬랙스", swatch: "#d6c3a3" },
    { title: "카멜 코트", category: "OUTER", subcategory: "코트", swatch: "#d6c3a3" },
    { title: "브라운 구두", category: "SHOES", subcategory: "구두", swatch: "#7b5539" },
  ];
  app.innerHTML = `<div class="auth">
    <section class="hero"><div class="wordmark">soriot</div>
      <div><h1>옷장에 있는 옷으로,<br>오늘 날씨에 맞게.</h1>
        <p>등록한 옷과 일기예보를 보고 바로 입을 수 있는 코디를 골라 드려요. 없는 옷을 지어내지 않고, 고른 이유까지 알려 드립니다.</p></div>
      <div class="flatlay" aria-hidden="true">${sample.map((s) => `<div class="visual">${GarmentArt.svg(s)}</div>`).join("")}</div></section>
    <section class="form-side"><form id="authForm">
      <div class="tabs"><button type="button" data-mode="login" class="${mode === "login" ? "active" : ""}">로그인</button>
        <button type="button" data-mode="register" class="${mode === "register" ? "active" : ""}">회원가입</button></div>
      <label for="username">아이디</label><input id="username" name="username" autocomplete="username" required placeholder="영문, 숫자 3~40자">
      <label for="password">비밀번호</label><input id="password" name="password" type="password" required placeholder="10자 이상"
        autocomplete="${mode === "login" ? "current-password" : "new-password"}">
      <button class="btn primary" style="width:100%;margin-top:22px;padding:12px">${mode === "login" ? "로그인" : "가입하고 시작하기"}</button>
    </form></section></div>`;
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

async function refreshCloset() { state.closet = (await safe(() => api("GET", "/api/closet")))?.items || []; }

async function render() {
  const usage = await safe(() => api("GET", "/api/me/usage"));
  const h = state.health;
  app.innerHTML = `<header class="topbar"><div class="inner"><div class="wordmark">soriot</div>
      <nav class="nav">${[["chat", "스타일리스트"], ["closet", "옷장"], ["analysis", "옷장 분석"]]
        .map(([k, l]) => `<button data-page="${k}" class="${state.page === k ? "active" : ""}">${l}</button>`).join("")}</nav>
      <div class="right">${usage ? `<span class="usage" title="${h.llmEnabled ? "AI 연결됨" : "AI 키가 설정되지 않음"}"><span class="status-dot ${h.llmEnabled && usage.remaining > 0 ? "" : "off"}"></span>${usage.remaining > 0 ? `오늘 남은 AI 질문 ${usage.remaining}회` : "AI 질문 소진, 규칙 엔진으로 답해요"}</span>` : ""}
        <button class="btn quiet" id="profileBtn">취향 설정</button><button class="btn quiet" id="logout">로그아웃</button></div></div></header>
    <main class="page" id="main"></main><dialog id="dialog"></dialog>`;
  app.querySelectorAll("[data-page]").forEach((b) => (b.onclick = () => { state.page = b.dataset.page; render(); }));
  $("#logout").onclick = () => logout();
  $("#profileBtn").onclick = openProfile;
  const main = $("#main");
  if (state.page === "chat") await chatPage(main);
  else if (state.page === "closet") closetPage(main);
  else analysisPage(main);
}

function emptyCloset() {
  return `<div class="empty"><h2>옷장이 비어 있어요</h2><p>샘플 옷장 14벌로 먼저 둘러보거나, 옷장 탭에서 내 옷을 등록해 보세요.</p>
    <button class="btn primary" id="seedDemo">샘플 옷장 불러오기</button></div>`;
}
function bindDemo(root) {
  $("#seedDemo", root)?.addEventListener("click", async () => {
    if (await safe(() => api("POST", "/api/closet/demo"))) { await refreshCloset(); toast("샘플 옷장을 불러왔어요."); render(); }
  });
}

// ---------------------------------------------------------------- chat
async function chatPage(main) {
  const convs = (await safe(() => api("GET", "/api/conversations"))) || [];
  if (!state.cid) state.cid = convs[0]?.id || (await safe(() => api("POST", "/api/conversations")))?.id;
  const history = (await safe(() => api("GET", `/api/conversations/${state.cid}/messages`))) || [];
  main.innerHTML = `<div class="chat-layout">
    <aside class="conversations"><button class="btn new" id="newConv">새 대화</button>
      ${convs.slice(0, 20).map((c) => `<button class="conv ${c.id === state.cid ? "active" : ""}" data-cid="${esc(c.id)}" title="${esc(c.title)}">${esc(c.title)}</button>`).join("")}</aside>
    <section class="thread" id="thread" aria-live="polite">
      ${state.closet.length ? "" : emptyCloset()}
      ${history.map((m) => (m.role === "user" ? `<div class="msg-user">${esc(m.reply)}</div>` : aiMessage(m))).join("")}
      ${history.length ? "" : `<div class="starter"><h2>오늘은 어디 가세요?</h2>
        <p class="muted">일정이나 날씨, 입고 싶은 옷을 말해 주면 옷장에서 골라 드려요.</p>
        <div class="prompts">${STARTERS.map((s) => `<button data-starter="${esc(s)}">${esc(s)}</button>`).join("")}</div></div>`}
    </section></div>
    <div class="composer"><form id="composer"><label class="sr-only" for="msg">메시지</label>
      <input id="msg" placeholder="예: 이번 주말 부산 여행 코디 골라줘" autocomplete="off" maxlength="2000"><button class="btn primary">보내기</button></form></div>`;
  bindDemo(main);
  hydrateImages(main);
  $("#newConv").onclick = async () => { const c = await safe(() => api("POST", "/api/conversations")); if (c) { state.cid = c.id; render(); } };
  main.querySelectorAll("[data-cid]").forEach((b) => (b.onclick = () => { state.cid = b.dataset.cid; render(); }));
  main.querySelectorAll("[data-starter]").forEach((b) => (b.onclick = () => send(b.dataset.starter)));
  $("#composer").onsubmit = (e) => { e.preventDefault(); const v = $("#msg").value.trim(); if (v) send(v); };
  if (state.pendingPrompt) { const p = state.pendingPrompt; state.pendingPrompt = null; send(p); }
  window.scrollTo(0, document.body.scrollHeight);
}

async function send(text) {
  if (state.busy) return;
  state.busy = true;
  const thread = $("#thread");
  thread.querySelector(".starter")?.remove();
  thread.insertAdjacentHTML("beforeend", `<div class="msg-user">${esc(text)}</div><p class="thinking" id="thinking">옷장과 날씨를 확인하고 있어요</p>`);
  $("#msg").value = "";
  $("#composer button").disabled = true;
  window.scrollTo(0, document.body.scrollHeight);
  const data = await safe(() => api("POST", "/api/chat", { message: text, conversationId: state.cid }));
  $("#thinking")?.remove();
  if (data) {
    thread.insertAdjacentHTML("beforeend", aiMessage(data));
    hydrateImages(thread);
    const active = document.querySelector(".conv.active");
    if (active && active.textContent === "새 대화") active.textContent = text.slice(0, 30);
  }
  $("#composer button").disabled = false;
  state.busy = false;
  window.scrollTo(0, document.body.scrollHeight);
}

// ---------------------------------------------------------------- closet
function garmentFields(d = {}) {
  return `<div class="form-row">
      <div><label for="f-title">이름</label><input id="f-title" name="title" value="${esc(d.title)}" required maxlength="120" placeholder="예: 네이비 울 니트"></div>
      <div><label for="f-cat">종류</label><select id="f-cat" name="category">${Object.entries(CATEGORIES).map(([k, v]) => `<option value="${k}" ${d.category === k ? "selected" : ""}>${v}</option>`).join("")}</select></div>
      <div><label for="f-sub">세부 종류</label><input id="f-sub" name="subcategory" value="${esc(d.subcategory)}" placeholder="셔츠, 슬랙스, 스니커즈"></div>
      <div><label for="f-colors">색상</label><input id="f-colors" name="colors" value="${esc((d.colors || []).join(", "))}" placeholder="네이비, 화이트"></div>
      <div><label for="f-pattern">패턴</label><input id="f-pattern" name="pattern" value="${esc(d.pattern || "무지")}" placeholder="무지, 체크, 스트라이프"></div>
      <div><label for="f-formality">격식 (1 운동복, 3 출근, 5 정장)</label><input id="f-formality" name="formality" type="number" min="1" max="5" value="${d.formality || 3}"></div>
    </div>
    <label>계절</label><div class="seasons">${Object.entries(SEASONS).map(([k, v]) => `<label><input type="checkbox" name="seasons" value="${k}" ${(d.seasons || []).includes(k) ? "checked" : ""}>${v}</label>`).join("")}</div>
    <label for="f-tags">어울리는 상황</label><input id="f-tags" name="tags" value="${esc((d.tags || []).join(", "))}" placeholder="출근, 데이트, 여행">
    <label for="f-desc">메모</label><textarea id="f-desc" name="description" rows="2">${esc(d.description)}</textarea>`;
}

function readGarment(form, imageId) {
  const f = new FormData(form);
  return { title: f.get("title"), category: f.get("category"), subcategory: f.get("subcategory"), colors: split(f.get("colors")),
    pattern: f.get("pattern"), formality: Number(f.get("formality")) || null, seasons: f.getAll("seasons"), tags: split(f.get("tags")),
    description: f.get("description"), imageId: imageId || null };
}

function closetPage(main) {
  const counts = state.closet.reduce((acc, g) => ({ ...acc, [g.category]: (acc[g.category] || 0) + 1 }), {});
  const shown = state.filter === "ALL" ? state.closet : state.closet.filter((g) => g.category === state.filter);
  main.innerHTML = `<div class="page-head"><div><h1>옷장</h1><p>${state.closet.length}벌. 사진을 올리면 AI가 종류와 색을 채워 드려요.</p></div>
      <button class="btn primary" id="addBtn">옷 추가</button></div>
    ${state.closet.length ? `<div class="filters" role="tablist">
      <button data-filter="ALL" class="${state.filter === "ALL" ? "active" : ""}">전체<span class="count">${state.closet.length}</span></button>
      ${Object.entries(CATEGORIES).filter(([k]) => counts[k]).map(([k, v]) => `<button data-filter="${k}" class="${state.filter === k ? "active" : ""}">${v}<span class="count">${counts[k]}</span></button>`).join("")}</div>
      <div class="closet-grid">${shown.map((g) => `<button class="tile" data-edit="${esc(g.id)}">${tile(g).replace(/^<figure class="tile ">|<\/figure>$/g, "")}</button>`).join("")}</div>`
      : emptyCloset()}`;
  bindDemo(main);
  hydrateImages(main);
  $("#addBtn").onclick = () => openGarmentDialog();
  main.querySelectorAll("[data-filter]").forEach((b) => (b.onclick = () => { state.filter = b.dataset.filter; closetPage(main); }));
  main.querySelectorAll("[data-edit]").forEach((b) => (b.onclick = () => openGarmentDialog(state.closet.find((g) => g.id === b.dataset.edit))));
}

function openGarmentDialog(item) {
  const dialog = $("#dialog");
  let imageId = item?.imageId || null;
  dialog.innerHTML = `<form id="garmentForm"><h2>${item ? "옷 정보 수정" : "옷 추가"}</h2>
    ${item ? "" : `<p class="muted" style="margin-top:6px">사진을 올리고 "사진으로 채우기"를 누르면 AI가 아래 항목을 제안해요. 확인 후 저장하세요.</p>
      <div style="display:flex;gap:14px;align-items:center;margin-top:14px"><div id="preview" class="visual" style="width:72px;aspect-ratio:3/4;background:var(--board);border-radius:6px;overflow:hidden"></div>
        <div style="flex:1"><input type="file" id="photo" accept="image/*"><button type="button" class="btn" id="autotag" style="margin-top:8px" disabled>사진으로 채우기</button>
        <span id="tagStatus" class="muted" style="margin-left:8px"></span></div></div>`}
    <div id="fields">${garmentFields(item)}</div>
    <div class="dialog-actions">${item ? `<button type="button" class="btn quiet danger" id="del">삭제</button>` : ""}
      <button type="button" class="btn" id="cancel">취소</button><button class="btn primary">저장</button></div></form>`;
  $("#cancel").onclick = () => dialog.close();
  if (!item) {
    $("#photo").onchange = async (e) => {
      const file = e.target.files[0];
      if (!file) return;
      const fd = new FormData(); fd.append("file", file);
      $("#tagStatus").textContent = "올리는 중";
      const res = await safe(() => api("POST", "/api/images", fd, true));
      $("#tagStatus").textContent = res ? "" : "업로드 실패";
      if (res) { imageId = res.imageId; $("#autotag").disabled = false; $("#preview").innerHTML = `<img src="${URL.createObjectURL(file)}" alt="" style="width:100%;height:100%;object-fit:cover">`; }
    };
    $("#autotag").onclick = async () => {
      $("#autotag").disabled = true; $("#tagStatus").textContent = "사진을 분석하는 중";
      const draft = await safe(() => api("POST", `/api/images/${imageId}/autotag`));
      $("#autotag").disabled = false;
      $("#tagStatus").textContent = draft ? `확신도 ${Math.round(draft.confidence * 100)}%, 확인 후 저장하세요` : "";
      if (draft) $("#fields").innerHTML = garmentFields(draft);
    };
  } else {
    $("#del").onclick = async () => {
      if (!confirm(`'${item.title}'을(를) 옷장에서 삭제할까요?`)) return;
      if (await safe(() => api("DELETE", `/api/closet/items/${item.id}`))) { dialog.close(); toast("삭제했어요."); await refreshCloset(); render(); }
    };
  }
  $("#garmentForm").onsubmit = async (e) => {
    e.preventDefault();
    const body = readGarment(e.target, imageId);
    const saved = await safe(() => (item ? api("PUT", `/api/closet/items/${item.id}`, body) : api("POST", "/api/closet/items", body)));
    if (saved) { dialog.close(); toast(item ? "수정했어요." : "옷장에 추가했어요."); await refreshCloset(); render(); }
  };
  dialog.showModal();
}

// ---------------------------------------------------------------- profile
async function openProfile() {
  const p = (await safe(() => api("GET", "/api/me/profile"))) || {};
  const dialog = $("#dialog");
  dialog.innerHTML = `<form id="profileForm"><h2>취향 설정</h2>
    <p class="muted" style="margin-top:6px">스타일리스트 답변과 추천 모두 이 설정을 반영해요.</p>
    <label for="p-gender">성별 (상품 검색에 사용)</label><select id="p-gender" name="gender">${[["", "선택 안 함"], ["여성", "여성"], ["남성", "남성"]]
      .map(([v, l]) => `<option value="${v}" ${p.gender === v ? "selected" : ""}>${l}</option>`).join("")}</select>
    <label for="p-style">좋아하는 스타일</label><input id="p-style" name="styleKeywords" value="${esc((p.styleKeywords || []).join(", "))}" placeholder="미니멀, 캐주얼, 클래식">
    <label for="p-avoid">피하고 싶은 색</label><input id="p-avoid" name="avoidColors" value="${esc((p.avoidColors || []).join(", "))}" placeholder="레드, 형광">
    <label for="p-notes">메모</label><input id="p-notes" name="notes" maxlength="200" value="${esc(p.notes)}" placeholder="예: 와이드 핏 선호, 키 160">
    <div class="dialog-actions"><button type="button" class="btn" id="cancel">취소</button><button class="btn primary">저장</button></div></form>`;
  $("#cancel").onclick = () => dialog.close();
  $("#profileForm").onsubmit = async (e) => {
    e.preventDefault();
    const f = new FormData(e.target);
    const saved = await safe(() => api("PUT", "/api/me/profile", { gender: f.get("gender"), styleKeywords: split(f.get("styleKeywords")),
      avoidColors: split(f.get("avoidColors")), notes: f.get("notes") }));
    if (saved) { dialog.close(); toast("취향을 저장했어요."); }
  };
  dialog.showModal();
}

// ---------------------------------------------------------------- analysis
function analysisPage(main) {
  if (!state.closet.length) { main.innerHTML = `<div class="page-head"><div><h1>옷장 분석</h1></div></div>${emptyCloset()}`; bindDemo(main); return; }
  const options = state.closet.map((g) => `<option value="${esc(g.id)}">${esc(g.title)}</option>`).join("");
  main.innerHTML = `<div class="page-head"><div><h1>옷장 분석</h1><p>AI 없이 규칙으로 계산해요. 스타일리스트가 답할 때 쓰는 것과 같은 엔진입니다.</p></div></div>
    <section class="panel"><h2>날씨에 맞춘 코디</h2><p class="muted">도시와 날짜, 상황을 고르면 지금 옷장으로 만들 수 있는 조합을 보여 줘요.</p>
      <form id="quick" class="form-row"><div><label for="q-city">도시</label><input id="q-city" name="city" value="서울"></div>
        <div><label for="q-day">날짜</label><select id="q-day" name="day"><option value="0">오늘</option><option value="1">내일</option><option value="2">모레</option></select></div>
        <div><label for="q-occ">상황</label><select id="q-occ" name="occasion"><option value="">상관없음</option>${OCCASIONS.map((o) => `<option>${o}</option>`).join("")}</select></div>
        <div><label for="q-form">원하는 격식 (1~5)</label><input id="q-form" name="formality" type="number" min="1" max="5" value="3"></div>
        <div style="align-self:end"><button class="btn primary" style="width:100%;padding:10px">코디 보기</button></div></form>
      <div id="quickOut" style="display:grid;gap:14px;margin-top:18px"></div></section>
    <section class="panel"><h2>다음에 사면 좋은 옷</h2><p class="muted" id="gapMethod">계산하는 중</p><div id="gaps"></div></section>
    <section class="panel"><h2>이 옷과 어울리는 옷</h2><p class="muted">옷 하나를 고르면 잘 맞는 조합을 찾아 드려요.</p>
      <label class="sr-only" for="pairTarget">기준 옷</label><select id="pairTarget" style="max-width:360px">${options}</select>
      <div id="pairOut" style="display:grid;gap:14px;margin-top:16px"></div></section>`;

  $("#quick").onsubmit = async (e) => {
    e.preventDefault();
    const f = new FormData(e.target);
    const out = $("#quickOut");
    out.innerHTML = `<p class="thinking">날씨를 확인하고 있어요</p>`;
    const w = await safe(() => api("GET", `/api/weather?city=${encodeURIComponent(f.get("city"))}&daysAhead=${f.get("day")}`));
    const res = await safe(() => api("POST", "/api/recommend", { temperature: w?.feelsLikeAvg ?? null, occasionTags: f.get("occasion") ? [f.get("occasion")] : [],
      targetFormality: Number(f.get("formality")), count: 3 }));
    out.innerHTML = weatherLine(w) + (res ? res.outfits.map((o, i) => lookCard(o, i)).join("") + (res.notice ? `<p class="muted">${esc(res.notice)}</p>` : "") : "");
    hydrateImages(out);
  };

  safe(() => api("GET", "/api/closet/gaps")).then((g) => {
    if (!g) return;
    $("#gapMethod").textContent = `지금 옷장으로 완성 코디 ${g.currentOutfits}개를 만들 수 있어요. 아래 옷을 하나 더하면 늘어나는 코디 수입니다.`;
    $("#gaps").innerHTML = g.suggestions.map((s) => `<div class="gap-item">${visual({ title: s.title, category: s.category, subcategory: s.title, swatch: swatchFor(s.title) })}
        <div><strong>${esc(s.title)}</strong><p class="muted">${esc(s.tags.join(", "))}에 잘 어울려요</p></div>
        <div class="gain"><strong>+${s.newOutfits}</strong><span class="muted">코디</span></div>
        <button class="btn" data-shop="${esc(s.title)}">상품 찾기</button></div>`).join("") || `<p>기본 아이템이 잘 갖춰져 있어요.</p>`;
    $("#gaps").querySelectorAll("[data-shop]").forEach((b) => (b.onclick = () => {
      state.pendingPrompt = `${b.dataset.shop}를 사려고 해. 내 옷장과 잘 어울리는 상품을 찾아줘`; state.page = "chat"; render();
    }));
  });

  const showPairs = async () => {
    const out = $("#pairOut");
    const r = await safe(() => api("GET", `/api/closet/items/${$("#pairTarget").value}/pairings`));
    if (!r) return;
    out.innerHTML = r.outfits.map((o, i) => lookCard(o, i)).join("") || `<p class="muted">함께 입을 만한 조합을 찾지 못했어요.</p>`;
    hydrateImages(out);
  };
  $("#pairTarget").onchange = showPairs;
  showPairs();
}

/* Gap suggestions have no stored swatch; derive one from the color word in the title. */
function swatchFor(title) {
  const map = [["화이트", "#f5f5f2"], ["블랙", "#1b1b1b"], ["그레이", "#9a9a9a"], ["네이비", "#1f2a44"], ["베이지", "#d6c3a3"], ["데님", "#4a6fa5"], ["인디고", "#4a6fa5"], ["브라운", "#7b5539"]];
  return (map.find(([k]) => title.includes(k)) || [null, "#cfcfcf"])[1];
}

boot();
