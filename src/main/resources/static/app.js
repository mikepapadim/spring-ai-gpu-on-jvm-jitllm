"use strict";

// One conversation per tab: each agent keeps its own session memory on the server under this id.
const session = (() => {
  try {
    let id = sessionStorage.getItem("playground-session");
    if (!id) { id = crypto.randomUUID(); sessionStorage.setItem("playground-session", id); }
    return id;
  } catch { return crypto.randomUUID(); }
})();

const SUGGESTIONS = [
  { agent: "JVM_DOCTOR", text: "How healthy is this JVM? Check the heap, the GC and the threads." },
  { agent: "JVM_DOCTOR", text: "Create a demo deadlock, then find it and tell me which threads and locks are involved." },
  { agent: "JVM_DOCTOR", text: "Record this JVM with JFR for 5 seconds and tell me where the time goes." },
  { agent: "CODE_REVIEWER", text: "Review this and run it:\nvar list = new java.util.ArrayList<Integer>(java.util.List.of(3, 1, 2));\nfor (Integer i : list) if (i == 1) list.remove(i);\nSystem.out.println(list);" },
  { agent: "JEP_LIBRARIAN", text: "What are scoped values, and in which JDK did they become final?" },
  { agent: "JEP_LIBRARIAN", text: "How do I call a C function without JNI in JDK 25?" },
];

const FEATURES = [
  ["route", "Structured output", "the router answers with a Java record"],
  ["search", "Tool search", "ToolSearchToolCallingAdvisor discloses tools on demand"],
  ["tool", "Tool calling", "@Tool methods, run by the ToolCallingAdvisor loop"],
  ["confirm", "Tool call confirmation", "the loop pauses for the user, statelessly"],
  ["rag", "Retrieval augmentation", "RetrievalAugmentationAdvisor over a SimpleVectorStore"],
  ["reasoning", "ReasoningPart", "the model's thinking, streamed apart from the answer"],
  ["session", "Session memory", "SessionAdvisors keep each agent's conversation"],
  ["mcp", "MCP server", "@McpTool methods for Claude Code and IDEs"],
  ["observe", "Observations", "every tool call seen through Micrometer"],
];

const $ = (sel, root = document) => root.querySelector(sel);
const turns = new Map();
let agentsInfo = [];

// ---------- start-up ----------

fetch("api/status").then(r => r.json()).then(status => {
  agentsInfo = status.agents;
  $("#stack").innerHTML = [
    ["Chat", status.chatModel], ["Embeddings", status.embeddingModel], ["JDK", status.java],
    ["Spring AI", "2.1.0"], ["Spring Boot", "4.2.0"], ["jitLLM", "3.1.1"],
  ].map(([k, v]) => `<span class="chip">${esc(k)} <b>${esc(v)}</b></span>`).join("");
  $("#agents").innerHTML = status.agents.map(a =>
    `<div class="agent" id="agent-${a.id}" style="--c: var(--${cssAgent(a.id)})"><b>${esc(a.title)}</b><p>${esc(a.description)}</p></div>`).join("");
  library(status.library);
});

$("#mcp-cmd").textContent = `claude mcp add --transport http jvm-agents ${location.origin}/mcp`;
$("#features").innerHTML = FEATURES.map(([id, name, what]) =>
  `<li id="f-${id}"><span>${esc(name)} <small>· ${esc(what)}</small></span></li>`).join("");
$("#suggestions").innerHTML = SUGGESTIONS.map((s, i) =>
  `<button class="suggestion" data-i="${i}" type="button"><span class="tag" style="color: var(--${cssAgent(s.agent)})">${esc(title(s.agent))}</span>${esc(s.text.split("\n")[0])}</button>`).join("");
document.querySelectorAll(".suggestion").forEach(b => b.addEventListener("click", () => {
  const s = SUGGESTIONS[+b.dataset.i];
  $("#message").value = s.text;
  send(s.text, "");
}));

$("#composer").addEventListener("submit", e => {
  e.preventDefault();
  const text = $("#message").value.trim();
  if (text) send(text, document.querySelector("input[name=agent]:checked").value);
});
$("#message").addEventListener("keydown", e => {
  if (e.key === "Enter" && !e.shiftKey) { e.preventDefault(); $("#composer").requestSubmit(); }
});

async function send(text, agent) {
  $("#message").value = "";
  $("#empty").hidden = true;
  const body = { session, message: text };
  if (agent) body.agent = agent;
  const res = await fetch("api/turns", { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) });
  const { turn } = await res.json();
  card(turn, text, false);
}

// ---------- the event stream ----------

const stream = new EventSource("api/events");
for (const type of ["turn", "route", "reasoning", "text", "tool", "sources", "confirm", "decided", "done", "error", "gpu", "library"]) {
  stream.addEventListener(type, e => handle(JSON.parse(e.data)));
}

function handle(event) {
  const { type, turn, data } = event;
  if (type === "gpu") return gpu(data);
  if (type === "library") return library(data);
  if (!turn) return;
  if (type === "turn") {
    if (!turns.has(turn)) card(turn, data.message, data.source === "mcp");
    if (data.source === "mcp") lightFeature("mcp");
    return;
  }
  const t = turns.get(turn);
  if (!t) return;
  switch (type) {
    case "route": return route(t, data);
    case "reasoning": return reasoning(t, data.text);
    case "text": t.text += data.text; t.answer.innerHTML = markdown(t.text); scrollDown(); return;
    case "tool": return tool(t, data);
    case "sources": return sources(t, data);
    case "confirm": return confirm(t, turn, data);
    case "decided": {
      const allowed = Object.values(data.decisions).every(Boolean);
      const actions = $(".actions", t.confirm);
      if (actions) actions.innerHTML = `<span class="verdict ${allowed ? "ok" : "no"}">${allowed ? "Allowed" : "Denied"}: the turn continues</span>`;
      return;
    }
    case "done": return done(t, data);
    case "error": t.el.querySelector(".agent-card").classList.remove("busy");
      t.answer.insertAdjacentHTML("afterend", `<div class="error">${esc(data.message)}</div>`); return;
  }
}

function card(turn, message, mcp) {
  if (turns.has(turn)) return turns.get(turn);
  $("#empty").hidden = true;
  const el = $("#turn-template").content.firstElementChild.cloneNode(true);
  if (mcp) el.classList.add("mcp");
  $(".bubble", el).textContent = message;
  $(".agent-card", el).classList.add("busy");
  $("#turns").appendChild(el);
  resetFeatures();
  lightFeature("session");
  const t = { el, text: "", reasoningText: "", steps: new Map(), answer: $(".answer", el), confirm: $(".confirm", el) };
  t.answer.classList.add("streaming");
  turns.set(turn, t);
  scrollDown();
  return t;
}

function route(t, d) {
  const cardEl = $(".agent-card", t.el);
  cardEl.classList.add(d.agent);
  $(".route-text", t.el).innerHTML = d.ms
    ? `Router → <b>${esc(d.title)}</b> · ${(d.ms / 1000).toFixed(1)} s · ${esc(d.reason)}`
    : `<b>${esc(d.title)}</b> · ${esc(d.reason)}`;
  document.querySelectorAll(".agent").forEach(a => a.classList.toggle("active", a.id === `agent-${d.agent}`));
  if (d.ms) lightFeature("route");
}

function reasoning(t, text) {
  const box = $(".thinking", t.el);
  box.hidden = false;
  t.reasoningText += text;
  $("pre", box).textContent = t.reasoningText;
  $(".count", box).textContent = `· ${t.reasoningText.split(/\s+/).length} words`;
  lightFeature("reasoning");
}

function tool(t, d) {
  lightFeature("observe");
  if (d.phase === "start") {
    const search = d.name === "toolSearchTool";
    lightFeature(search ? "search" : "tool");
    const li = document.createElement("li");
    li.innerHTML = `<details class="step running ${search ? "search" : ""}"><summary>
        <span class="icon">${search ? "⌕" : "⚙"}</span>
        <span class="name">${esc(search ? "toolSearchTool" : d.name)}</span>
        <span class="args">${esc(search ? safeJson(d.arguments).query ?? d.arguments : compact(d.arguments))}</span>
        <span class="found"></span><span class="ms"></span></summary><pre></pre></details>`;
    $(".timeline", t.el).appendChild(li);
    t.steps.set(d.name + "#" + d.id, li);
    scrollDown();
    return;
  }
  const li = t.steps.get(d.name + "#" + d.id);
  if (!li) return;
  t.steps.delete(d.name + "#" + d.id);
  const step = $(".step", li);
  step.classList.remove("running");
  if (d.failed) step.classList.add("failed");
  $(".ms", li).textContent = `${d.ms} ms`;
  if (d.name === "toolSearchTool") {
    const found = safeJson(d.result);
    if (Array.isArray(found)) $(".found", li).innerHTML = "→ " + found.map(n => `<code>${esc(n)}</code>`).join("");
  }
  $("pre", li).textContent = pretty(d.result);
}

function sources(t, d) {
  lightFeature("rag");
  const box = $(".sources", t.el);
  box.hidden = false;
  box.innerHTML = d.documents.map(s => `<a class="source" href="${esc(s.url)}" target="_blank" rel="noopener">
      <span class="jep">JEP ${esc(s.jep)}</span> <span class="meta">JDK ${esc(s.release)} · ${esc(s.section)}</span>
      <div>${esc(s.title.replace(/^JEP \d+:\s*/, ""))}</div>
      <div class="bar"><span style="width:${Math.round((s.score || 0) * 100)}%"></span></div></a>`).join("");
}

function confirm(t, turn, d) {
  lightFeature("confirm");
  $(".agent-card", t.el).classList.remove("busy");
  t.answer.classList.remove("streaming");
  const box = t.confirm;
  box.hidden = false;
  const gated = d.calls.filter(c => c.needsConfirmation);
  box.innerHTML = `<h4>The agent wants to run ${gated.length === 1 ? "a tool" : gated.length + " tools"} that change${gated.length === 1 ? "s" : ""} the JVM</h4>
    ${d.calls.map(c => `<div class="call"><span>${c.needsConfirmation ? "⚠" : "✓"}</span><code>${esc(c.name)}(${esc(compact(c.arguments))})</code></div>`).join("")}
    <div class="actions"><button class="btn allow" type="button">Allow</button><button class="btn deny" type="button">Deny</button></div>`;
  const decide = allow => {
    box.querySelectorAll("button").forEach(b => b.disabled = true);
    $(".agent-card", t.el).classList.add("busy");
    t.answer.classList.add("streaming");
    const allowed = Object.fromEntries(d.calls.map(c => [c.key, allow || !c.needsConfirmation]));
    fetch(`api/turns/${turn}/decisions`, { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify({ allowed }) });
  };
  $(".allow", box).addEventListener("click", () => decide(true));
  $(".deny", box).addEventListener("click", () => decide(false));
  scrollDown();
}

function done(t, d) {
  $(".agent-card", t.el).classList.remove("busy");
  t.answer.classList.remove("streaming");
  const parts = [`${(d.ms / 1000).toFixed(1)} s`];
  if (d.promptTokens != null) parts.push(`${d.promptTokens} prompt + ${d.completionTokens} generated tokens`);
  if (d.tokensPerSecond) { parts.push(`${d.tokensPerSecond.toFixed(1)} tok/s`); tps.push(d.tokensPerSecond); draw("c-tps", tps, 0, Math.max(60, ...tps)); $("#g-tps").textContent = `${d.tokensPerSecond.toFixed(1)} tok/s`; }
  if (d.onGpu) parts.push("on the GPU");
  $(".metrics", t.el).innerHTML = parts.map(p => `<span>${esc(p)}</span>`).join("");
}

// ---------- side panel ----------

const busy = [], power = [], mem = [], tps = [];
function gpu(d) {
  $("#gpu-name").textContent = d.name;
  $("#gpu-hint").textContent = `${d.temperatureC} °C · sampled from nvidia-smi twice a second`;
  push(busy, d.busy); push(power, d.powerW); push(mem, d.memoryUsedMb / 1024);
  $("#g-busy").textContent = `${d.busy.toFixed(0)} %`;
  $("#g-power").textContent = `${d.powerW.toFixed(0)} W`;
  $("#g-mem").textContent = `${(d.memoryUsedMb / 1024).toFixed(1)} / ${(d.memoryTotalMb / 1024).toFixed(0)} GB`;
  draw("c-busy", busy, 0, 100); draw("c-power", power, 0, Math.max(100, ...power)); draw("c-mem", mem, 0, d.memoryTotalMb / 1024);
}
function push(series, v) { series.push(v); if (series.length > 240) series.shift(); }
function draw(id, series, min, max) {
  const c = document.getElementById(id), g = c.getContext("2d");
  const w = c.width = c.clientWidth * devicePixelRatio, h = c.height = 44 * devicePixelRatio;
  g.clearRect(0, 0, w, h);
  if (series.length < 2) return;
  const x = i => (i / (series.length - 1)) * w, y = v => h - ((v - min) / (max - min || 1)) * (h - 4) - 2;
  const grad = g.createLinearGradient(0, 0, 0, h);
  grad.addColorStop(0, "rgba(109,179,63,0.45)"); grad.addColorStop(1, "rgba(109,179,63,0)");
  g.beginPath(); g.moveTo(0, h);
  series.forEach((v, i) => g.lineTo(x(i), y(v)));
  g.lineTo(w, h); g.closePath(); g.fillStyle = grad; g.fill();
  g.beginPath(); series.forEach((v, i) => i ? g.lineTo(x(i), y(v)) : g.moveTo(x(i), y(v)));
  g.strokeStyle = "#6db33f"; g.lineWidth = 1.5 * devicePixelRatio; g.stroke();
}
function library(d) {
  const text = d.state === "READY" ? `${d.progress || "ready"}` : `${d.state.toLowerCase()}: ${d.progress || "…"}`;
  $("#library").textContent = text;
}
function resetFeatures() { document.querySelectorAll(".features li").forEach(li => li.classList.remove("on")); }
function lightFeature(id) { document.getElementById("f-" + id)?.classList.add("on"); }

// ---------- helpers ----------

function title(id) { return ({ JVM_DOCTOR: "JVM Doctor", CODE_REVIEWER: "Code Reviewer", JEP_LIBRARIAN: "JEP Librarian" })[id] || id; }
function cssAgent(id) { return ({ JVM_DOCTOR: "doctor", CODE_REVIEWER: "reviewer", JEP_LIBRARIAN: "librarian" })[id] || "accent"; }
function esc(v) { return String(v ?? "").replace(/[&<>"']/g, c => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" })[c]); }
function safeJson(s) { try { return JSON.parse(s); } catch { return {}; } }
function compact(s) { const v = safeJson(s); return Object.keys(v).length ? Object.entries(v).map(([k, x]) => `${k}: ${typeof x === "string" ? x.replace(/\s+/g, " ").slice(0, 80) : JSON.stringify(x)}`).join(", ") : (s === "{}" ? "" : s); }
function pretty(s) { try { const v = JSON.parse(s); return typeof v === "string" ? v : JSON.stringify(v, null, 2); } catch { return s; } }
function scrollDown() { window.scrollTo({ top: document.body.scrollHeight, behavior: "smooth" }); }

// A small Markdown renderer for the answers: headings, emphasis, code, lists, tables, links.
function markdown(src) {
  const lines = src.replace(/\r/g, "").split("\n");
  let html = "", i = 0;
  const inline = s => esc(s)
    .replace(/`([^`]+)`/g, "<code>$1</code>")
    .replace(/\*\*([^*]+)\*\*/g, "<strong>$1</strong>")
    .replace(/(^|[^*])\*([^*\s][^*]*)\*/g, "$1<em>$2</em>")
    .replace(/\[([^\]]+)\]\((https?:[^)\s]+)\)/g, '<a href="$2" target="_blank" rel="noopener">$1</a>');
  while (i < lines.length) {
    const line = lines[i];
    if (line.trimStart().startsWith("```")) {
      const indent = line.length - line.trimStart().length, code = []; i++;
      while (i < lines.length && !lines[i].trimStart().startsWith("```")) code.push(lines[i++].slice(Math.min(indent, lines[i - 1].length - lines[i - 1].trimStart().length)));
      i++; html += `<pre><code>${esc(code.join("\n"))}</code></pre>`; continue;
    }
    if (/^\s*\|.*\|\s*$/.test(line) && i + 1 < lines.length && /^\s*\|[\s:|-]+\|\s*$/.test(lines[i + 1])) {
      const row = l => l.trim().replace(/^\||\|$/g, "").split("|").map(c => c.trim());
      const head = row(line); i += 2; const body = [];
      while (i < lines.length && /^\s*\|.*\|\s*$/.test(lines[i])) body.push(row(lines[i++]));
      html += `<table><thead><tr>${head.map(c => `<th>${inline(c)}</th>`).join("")}</tr></thead><tbody>${body.map(r => `<tr>${r.map(c => `<td>${inline(c)}</td>`).join("")}</tr>`).join("")}</tbody></table>`;
      continue;
    }
    const h = line.match(/^(#{1,4})\s+(.*)$/);
    if (h) { html += `<h${h[1].length}>${inline(h[2])}</h${h[1].length}>`; i++; continue; }
    if (/^\s*([-*]|\d+\.)\s+/.test(line)) {
      const ordered = /^\s*\d+\./.test(line), start = ordered ? parseInt(line, 10) : 1, items = [];
      while (i < lines.length && /^\s*([-*]|\d+\.)\s+/.test(lines[i])) items.push(lines[i++].replace(/^\s*([-*]|\d+\.)\s+/, ""));
      html += `<${ordered ? `ol start="${start}"` : "ul"}>${items.map(it => `<li>${inline(it)}</li>`).join("")}</${ordered ? "ol" : "ul"}>`; continue;
    }
    if (!line.trim()) { i++; continue; }
    const para = [];
    while (i < lines.length && lines[i].trim() && !/^(\s*```|#{1,4}\s|\s*([-*]|\d+\.)\s|\s*\|)/.test(lines[i])) para.push(lines[i++]);
    if (para.length) html += `<p>${inline(para.join(" "))}</p>`; else i++;
  }
  return html;
}
