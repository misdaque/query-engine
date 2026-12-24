'use strict';

const $ = selector => document.querySelector(selector);
const input = $('#question');
const thread = $('#thread');
const mobile = matchMedia('(max-width: 850px)');
const chats = [];
let active;
let user = 'demo-user';
let guest = false;

const cacheReads = $('#cache-reads');
const cacheKey = 'query-engine.readSemanticCache';
let preferCache = true;
try {
  preferCache = localStorage.getItem(cacheKey) !== 'false';
} catch { /* Storage is optional. Keep the preference in this tab. */ }

// Reflects cache availability and the saved preference in the checkbox.
function showCacheSetting(available) {
  cacheReads.disabled = !available;
  cacheReads.checked = available && preferCache;
  const note = $('#cache-note');
  note.hidden = cacheReads.checked;
  note.textContent = (available ? '' : 'Cache reads are disabled on the server. ') +
    'Each question uses RAG and the LLM. Five-star feedback still saves SQL.';
}
cacheReads.onchange = () => {
  preferCache = cacheReads.checked;
  showCacheSetting(true);
  try {
    localStorage.setItem(cacheKey, String(preferCache));
  } catch { /* The current tab still uses the selected setting. */ }
};
showCacheSetting(true);

// Render all database and model output as plain text.
function el(tag, text, className) {
  const node = document.createElement(tag);
  if (text != null) node.textContent = text;
  if (className) node.className = className;
  return node;
}

// Creates a button with an action and an optional icon.
function button(text, action, icon) {
  const node = el('button', text);
  node.type = 'button';
  node.onclick = action;
  if (icon) {
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    const use = document.createElementNS(svg.namespaceURI, 'use');
    use.setAttribute('href', '#' + icon);
    svg.append(use);
    node.prepend(svg);
  }
  return node;
}

// Calls a query-engine endpoint and exposes structured errors to the chat.
async function api(path, data) {
  const response = await fetch('/api/v1' + path, {
    method: data ? 'POST' : 'GET',
    headers: data ? {'Content-Type': 'application/json'} : {},
    body: data ? JSON.stringify(data) : undefined,
    cache: 'no-store'
  });
  const result = await response.json().catch(() => null);
  if (!response.ok || !result) {
    const error = new Error(result?.message || 'The query service is unavailable. Check the connection and try again.');
    error.code = result?.code;
    error.queryId = result?.queryId;
    error.diagnostics = result?.diagnostics;
    throw error;
  }
  return result;
}

// Fetches service readiness and updates the details display.
async function diagnostics() {
  $('#refresh').disabled = true;
  let status;
  try {
    status = await api('/diagnostics');
  } catch {
    status = {};
  }
  renderDiagnostics(status);
  $('#refresh').disabled = false;
}

// Renders database and provider readiness in the chat header and details dialog.
function renderDiagnostics(status) {
  if (typeof status.semanticCacheReadsEnabled === 'boolean') {
    showCacheSetting(status.semanticCacheReadsEnabled);
  }
  const schema = status.knowledge;
  const connected = status.business && status.business !== 'unavailable';
  const ready = connected && schema?.vectors?.length;
  $('#dbname').textContent = connected ? status.business : 'Database offline';
  $('#light').classList.toggle('ready', Boolean(ready));
  $('#model span').textContent = status.model === 'qwen2.5-coder:7b'
    ? 'Qwen2.5 Coder 7B' : status.model || 'Model unavailable';
  const info = {
    'Database': connected ? status.business : 'Unavailable',
    'Schema index': ready ? 'Version ' + schema.schemaVersion : 'Unavailable',
    'Tables': schema?.tables, 'Columns': schema?.columns,
    'Redis sessions': status.redis ? 'Available' : 'Unavailable',
    'SQL model': status.model, 'Embedding model': status.embedding
  };
  const dl = $('#details dl');
  dl.replaceChildren();
  for (const [key, value] of Object.entries(info)) {
    dl.append(el('dt', key), el('dd', value ?? '—'));
  }
}

// Lists conversations containing the current filter text.
function recent() {
  const list = $('#recent');
  const filter = $('#filter').value.trim().toLowerCase();
  list.replaceChildren();
  for (const chat of chats) {
    if (!chat.turns.some(t => t.text.toLowerCase().includes(filter))) continue;
    const item = button('', () => openChat(chat), 'bubble');
    item.title = chat.turns[0].text;
    item.append(el('span', item.title));
    item.classList.toggle('active', chat === active);
    list.append(item);
  }
  if (!list.childElementCount) list.append(el('p', filter ? 'No matching chats' : 'Your chats will appear here.'));
}

// Restores a conversation and its draft in the main panel.
function openChat(chat) {
  active = chat;
  guest = chat.guest;
  if (!guest) user = chat.user;
  document.body.classList.remove('open');
  $('#filter').value = '';
  input.value = chat.draft;
  const label = chat.guest ? 'Guest' : chat.user === 'demo-user' ? 'Demo user' : chat.user;
  $('#username').textContent = label;
  $('#avatar').textContent = label.split(/[ _-]+/).map(word => word[0]).join('').slice(0,2).toUpperCase() || 'U';
  render();
  thread.scrollTop = thread.scrollHeight;
}

// Opens an empty conversation for the current user or guest.
function newChat() {
  openChat({user, guest, turns: [], draft: '', parent: null, replyTarget: null, sessionId: null, busy: false});
}

// Sets the turn used as context for the next question.
function setParent(chat, turn) {
  chat.parent = turn;
  // Keep the selected result available if the user switches back before sending.
  if (turn) chat.replyTarget = turn;
}

// Updates the composer controls, prompt text, and input height.
function composer() {
  input.setCustomValidity('');
  const {parent, replyTarget} = active;
  $('#context').hidden = !replyTarget;
  $('#follow-up span').textContent = replyTarget?.clarify ? 'Clarify' : 'Follow-up';
  $('#follow-up').setAttribute('aria-pressed', String(Boolean(parent)));
  $('#new-question').setAttribute('aria-pressed', String(!parent));
  $('#follow-up').disabled = $('#new-question').disabled = active.busy;
  const note = $('#context-note');
  note.textContent = parent ? '“' + parent.text + '”' : replyTarget ? 'Ignores earlier messages' : '';
  note.title = parent?.question || '';
  input.placeholder = parent ? (parent.clarify ? 'Add the missing details…' : 'Ask a follow-up…')
    : active.guest ? 'Ask a standalone question…' : replyTarget ? 'Ask a new question…' : 'Ask a question about your data…';
  input.rows = active.turns.length ? 1 : 2;
  input.style.height = 'auto';
  input.style.height = input.scrollHeight + 'px';
  $('#send').disabled = active.busy || !input.value.trim();
}

// Selects a prior turn and focuses the question input.
function replyTo(turn) {
  setParent(active, turn);
  composer();
  input.focus();
}

// Builds an answer heading with optional details and token usage.
function heading(title, subtitle, usage, confidence) {
  const node = el('div', null, 'answer');
  const logo = el('img');
  logo.src = 'mark.svg';
  logo.alt = '';
  node.append(logo, title);
  if (subtitle) node.append(el('small', subtitle));
  if (usage) node.append(usageView(usage));
  if (confidence) node.append(confidenceView(confidence));
  return node;
}

function confidenceView(report) {
  const details = el('details', null, 'confidence');
  const format = score => Number.isFinite(score) ? (score * 100).toFixed(1) + '%' : 'Unavailable';
  const cached = report.status === 'NOT_APPLICABLE';
  const partial = report.status === 'PARTIAL';
  const label = cached ? 'Cached SQL' : format(report.sql?.score);
  details.append(el('summary', 'SQL generation confidence · ' + label + (partial ? ' · Partial' : '')));
  if (cached) {
    details.append(el('p', 'This answer reused a saved query. No SQL was generated for this request.'));
    return details;
  }
  if (report.status === 'UNAVAILABLE') {
    details.append(el('p', 'A generation score could not be measured for this query.'));
    return details;
  }
  details.append(el('p', 'Scores range from 0% to 100% and describe how likely the generated tokens were. Even a high score can accompany incorrect SQL.'));
  const row = (label, field) => [label, format(field?.score), field?.tokenCount ?? '—',
    field ? field.scoredBytes + ' / ' + field.totalBytes : '—'];
  const rows = [row('SQL', report.sql)];
  for (const [name, field] of Object.entries(report.parameters || {})) rows.push(row('Parameter · ' + name, field));
  details.append(dataTable({columns: ['Field', 'Score', 'Tokens', 'Bytes scored'], rows}));
  if (partial) details.append(el('p', 'Some fields have missing or incomplete token measurements.'));
  return details;
}

// Renders expandable token usage for an answer.
function usageView(usage) {
  const details = el('details', null, 'usage');
  const format = value => value == null ? 'Unknown' : value.toLocaleString();
  const label = usage.totalTokens == null
    ? (usage.measurement === 'PARTIAL' ? 'Partial token usage' : 'Token usage unavailable')
    : format(usage.totalTokens) + (usage.totalTokens === 1 ? ' token' : ' tokens');
  details.append(el('summary', label));
  const rows = usageRows(usage, format);
  details.append(dataTable({columns: ['Operation', 'Model', 'Input', 'Output', 'Total'], rows}));
  if (usage.totalTokens == null) {
    details.append(el('p', 'The provider did not report all counts. The total is unknown.', 'hint'));
  }
  return details;
}

// Builds token counts for each provider call, including cached or skipped operations.
function usageRows(usage, format) {
  const labels = {
    INTENT: 'Intent classification',
    QUESTION_EMBEDDING: 'Question embedding',
    SQL_GENERATION: 'SQL generation',
    QUERY_EXPLANATION: 'Explanation'
  };
  const rows = [];
  if (usage.embeddingCache !== 'MISS') {
    const status = usage.embeddingCache === 'HIT' ? 'cached vector' : 'skipped';
    rows.push(['Question embedding · ' + status, '—', 0, 0, 0]);
  }
  let attempt = 0;
  for (const call of usage.calls) {
    const counts = call.usage;
    let stage = labels[call.operation] || call.operation;
    if (call.operation === 'SQL_GENERATION' && usage.generation.attempts > 1) {
      stage += ' · attempt ' + (++attempt);
    }
    rows.push([stage, call.model, format(counts.inputTokens), format(counts.outputTokens),
      format(counts.totalTokens)]);
  }
  if (!usage.generation.attempts) rows.push(['SQL generation · skipped', '—', 0, 0, 0]);
  rows.push(['Total', '', format(usage.totalInputTokens), format(usage.totalOutputTokens), format(usage.totalTokens)]);
  return rows;
}

// Renders query results in column order.
function dataTable(result) {
  const wrap = el('div', null, 'scroll');
  const table = el('table');
  const head = table.createTHead().insertRow();
  result.columns.forEach(name => head.append(el('th', name)));
  const body = table.createTBody();
  for (const values of result.rows) {
    const row = body.insertRow();
    for (const value of values) row.append(el('td', value ?? 'NULL'));
  }
  wrap.append(table);
  return wrap;
}

// Renders the rationale, calculation steps, and limitations.
function explanationView(explanation) {
  const section = el('section', null, 'explanation');
  const {rationale, steps, limitations} = explanation;
  if (rationale) {
    section.append(el('strong', 'Why this approach'), el('p', rationale));
  }
  const details = el('details');
  details.open = !rationale;
  const list = el('ul');
  steps.forEach(step => list.append(el('li', step)));
  details.append(el('summary', 'How the result was calculated'), list);
  section.append(details);
  limitations.forEach(note => section.append(el('p', note, 'notice')));
  return section;
}

// Renders executed SQL and parameters with a copy action.
function sqlView(result) {
  const details = el('details');
  details.ontoggle = () => {
    if (details.open) details.scrollIntoView({block:'nearest'});
  };
  details.append(el('summary', 'View SQL'), el('pre', result.sql));
  if (Object.keys(result.parameters).length) {
    details.append(el('strong', 'Parameters'), el('pre', JSON.stringify(result.parameters, null, 2)));
  }
  const copy = button('Copy SQL', async () => {
    try {
      await navigator.clipboard.writeText(result.sql);
      copy.textContent = 'Copied';
    } catch {
      copy.textContent = 'Select the SQL to copy it manually';
    }
  }, 'copy');
  details.append(copy, el('p', 'Query ID: ' + result.queryId, 'hint'));
  return details;
}

// Builds the five available feedback choices for a turn.
function rating(turn, owner) {
  const section = el('details');
  section.append(el('summary', 'Rate result'));
  const choices = el('div', null, 'actions');
  const note = el('p', 'Ratings are final. Five stars approves this SQL for indexing. Lower ratings can suspend a reused template.', 'hint');
  for (let value = 1; value <= 5; value++) {
    choices.append(button(value + ' ★', () => saveRating(turn, owner, value, section, note)));
  }
  section.append(note, choices);
  return section;
}

// Saves one rating and updates its controls with the result.
async function saveRating(turn, owner, value, section, note) {
  if (turn.ratingPending || turn.rating) return;
  turn.ratingPending = true;
  note.textContent = 'Saving…';
  try {
    const state = await api('/queries/' + turn.result.queryId + '/feedback', {userId:owner, rating:value});
    turn.rating = 'Rated ' + state.rating + '/5 · ' + state.status.toLowerCase().replaceAll('_',' ');
    section.replaceWith(el('span', turn.rating, 'hint'));
  } catch (error) {
    note.textContent = error.message;
  } finally {
    turn.ratingPending = false;
  }
}

// Renders a turn and its available follow-up actions.
function message(turn) {
  const node = el('article', null, 'turn');
  node.append(el('p', turn.text, 'question'));
  const actions = el('div', null, 'actions');
  if (turn.error) {
    renderTurnError(node, actions, turn);
  } else if (turn.result) {
    renderTurnResult(node, actions, turn);
  } else {
    const waiting = heading('Running your question…');
    waiting.classList.add('waiting');
    node.append(waiting);
  }
  if (!active.guest && (turn.clarify || turn.result)) {
    const reply = button(turn.clarify ? 'Clarify' : 'Follow up', () => replyTo(turn), 'reply');
    reply.disabled = active.busy;
    actions.prepend(reply);
  }
  node.append(actions);
  return node;
}

// Renders a query error and adds an action to edit the original question.
function renderTurnError(node, actions, turn) {
  const needsDetail = turn.error.code === 'CLARIFICATION_REQUIRED';
  node.append(heading(needsDetail ? 'One more detail' : 'Couldn’t answer this question',
    null, turn.error.diagnostics?.tokenUsage));
  node.append(el('p', turn.error.message, 'notice'));
  if (turn.error.queryId) node.append(el('p', 'Query ID: ' + turn.error.queryId, 'hint'));
  const edit = button('Edit question', () => {
    active.draft = input.value = turn.text;
    replyTo(turn.parent);
  });
  edit.disabled = active.busy;
  actions.append(edit);
}

// Renders result details, SQL, and the current rating controls.
function renderTurnResult(node, actions, turn) {
  const r = turn.result;
  const sources = {LLM_GENERATED:'LLM generated', FEEDBACK_CORRECTED:'Refined query',
    SEMANTIC_CACHE:'Semantic cache', EXACT_CACHE:'Exact cache'};
  const count = r.rowCount + (r.rowCount === 1 ? ' row' : ' rows') + (r.truncated ? ' · Truncated' : '');
  const time = r.latencyMs < 1000 ? r.latencyMs + ' ms' : (r.latencyMs / 1000).toFixed(2) + ' s';
  node.append(heading(count, (sources[r.source] || r.source) + ' · ' + time, r.diagnostics?.tokenUsage, r.confidence));
  if (r.explanation) node.append(explanationView(r.explanation));
  node.append(r.rowCount ? dataTable(r) : el('p', 'No matching rows. Try changing the filters.'));
  if (turn.parent?.result?.sql === r.sql && JSON.stringify(turn.parent.result.parameters) === JSON.stringify(r.parameters)) {
    node.append(el('p', 'The SQL and parameters are unchanged. Check whether the model applied your correction.', 'notice'));
  }
  node.append(sqlView(r));
  actions.append(turn.rating ? el('span', turn.rating, 'hint') : rating(turn, active.user));
}

// Refreshes the active chat, recent conversations, and composer.
function render() {
  $('#workspace').classList.toggle('started', active.turns.length > 0);
  thread.replaceChildren(...active.turns.map(message));
  recent();
  composer();
}

// Routes a turn to the guest, refinement, or session query endpoint.
async function run(chat, turn) {
  const readSemanticCache = cacheReads.checked;
  if (chat.guest) return api('/chat/query/guest', {question:turn.text, readSemanticCache});
  const userId = chat.user;
  if (!chat.sessionId) chat.sessionId = (await api('/sessions', {userId})).sessionId;
  const session = {userId, sessionId:chat.sessionId, readSemanticCache};
  // Only successful executions have SQL to refine. A clarification is a new question
  // comprising the unresolved request and the user's answer to the model.
  if (turn.parent?.result) {
    return api('/queries/' + turn.parent.result.queryId + '/refine', {...session, correction:turn.text});
  }
  return api('/chat/query', {...session, question:turn.question});
}

// Validates the question, executes the turn, and refreshes the active chat.
async function submit(event) {
  event.preventDefault();
  const chat = active;
  const text = input.value.trim();
  if (chat.busy || !text) return;
  const parent = chat.parent;
  const question = parent ? parent.question + (parent.clarify ? '\nClarification: ' : '\nCorrection: ') + text : text;
  if (question.length > 2000) {
    input.setCustomValidity('The question and its follow-ups exceed 2,000 characters. Shorten your message or select New question.');
    input.reportValidity();
    return;
  }
  const turn = {text, question, parent};
  startTurn(chat, turn);
  try {
    turn.result = await run(chat, turn);
    if (!chat.guest) setParent(chat, turn);
  } catch (error) {
    handleTurnError(chat, turn, error);
  } finally {
    chat.busy = false;
    if (chat === active) {
      render();
      thread.scrollTop = Math.min(thread.scrollHeight, thread.lastElementChild.offsetTop - thread.offsetTop - 16);
    }
  }
}

// Queues a turn, resets the composer, and shows the pending response.
function startTurn(chat, turn) {
  if (!chat.turns.length) chats.unshift(chat);
  chat.turns.push(turn);
  chat.draft = input.value = '';
  chat.busy = true;
  render();
  thread.scrollTop = thread.scrollHeight;
}

// Records a failed turn and resets expired sessions for the next submission.
function handleTurnError(chat, turn, error) {
  turn.error = error;
  if (error.code === 'REJECTED' && error.diagnostics?.failureStage === 'INTENT') {
    setParent(chat, null);
    chat.replyTarget = null;
    turn.parent = null; // Editing a rejected refinement must also start fresh.
  }
  turn.clarify = error.code === 'CLARIFICATION_REQUIRED' && !chat.guest;
  if (turn.clarify) setParent(chat, turn);
  if (error.code === 'NOT_FOUND' && !chat.guest) {
    chat.sessionId = null;
    turn.error = new Error('The session or query expired. Edit and resend to open a new session.');
  }
}

$('#composer').onsubmit = submit;
$('#follow-up').onclick = () => replyTo(active.replyTarget);
$('#new-question').onclick = () => replyTo(null);
input.oninput = () => {
  active.draft = input.value;
  composer();
};
input.onkeydown = event => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault();
    $('#composer').requestSubmit();
  }
};
for (const item of document.querySelectorAll('#suggestions button')) {
  item.onclick = () => {
    input.value = item.textContent;
    input.oninput();
    input.focus();
    const slot = input.value.indexOf('[table]');
    if (slot >= 0) input.setSelectionRange(slot, slot + '[table]'.length);
  };
}
$('#new').onclick = () => { newChat(); input.focus(); };
$('#filter').oninput = recent;
$('#hide').onclick = $('#scrim').onclick = () => {
  document.body.classList.remove('open');
  if (!mobile.matches) document.body.classList.add('closed');
};
$('#show').onclick = () => {
  document.body.classList.remove('closed');
  if (mobile.matches) document.body.classList.add('open');
};
if (!/Mac|iPhone|iPad/.test(navigator.platform)) $('kbd').textContent = 'Ctrl K';
document.addEventListener('keydown', e => {
  if ($('dialog[open]')) return;
  if (e.key === 'Escape') document.body.classList.remove('open');
  if ((e.metaKey || e.ctrlKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault();
    $('#new').click();
  }
});
$('#theme').onclick = () => {
  const dark = document.documentElement.classList.toggle('dark');
  $('#theme use').setAttribute('href', dark ? '#sun' : '#moon');
  $('#theme').setAttribute('aria-pressed', String(dark));
};
$('#database').onclick = () => { $('#details').showModal(); diagnostics(); };
$('#refresh').onclick = diagnostics;
$('#profile').onclick = () => {
  $('#userid').value = active.guest ? user : active.user;
  $('#guest').checked = $('#userid').disabled = active.guest;
  $('#settings').showModal();
};
$('#guest').onchange = () => { $('#userid').disabled = $('#guest').checked; };
$('#choose').onsubmit = e => {
  e.preventDefault();
  guest = $('#guest').checked;
  if (!guest) user = $('#userid').value;
  $('#settings').close();
  newChat();
};

// A folded ribbon of dots, drawn locally at high resolution.
function drawWave() {
  const canvas = $('canvas');
  const ctx = canvas.getContext('2d');
  const {width, height} = canvas;
  const color = ctx.createLinearGradient(0, 0, width, 0);
  color.addColorStop(0, '#ffad45');
  color.addColorStop(.32, '#ff651d');
  color.addColorStop(.6, '#ff3f36');
  color.addColorStop(1, '#ff7896');
  ctx.fillStyle = color;
  for (let j = 0; j < 35; j++) {
    const v = j / 34;
    for (let i = 1; i < 185; i++) {
      const u = i / 185;
      const envelope = Math.sin(Math.PI * u);
      const y = 0.52 + envelope * (0.23 * Math.sin(11*u + v*3.7 - 2.7)
        + 0.15 * Math.cos(5*u - 3*v + 1.1) + 0.26 * (v-.5));
      const radius = (.7 + 1.65*envelope) * (1 - .35*v);
      ctx.globalAlpha = (.95 - .52*v) * Math.pow(envelope, .8);
      ctx.beginPath();
      ctx.arc(u*width, y*height, radius, 0, Math.PI*2);
      ctx.fill();
    }
  }
}

drawWave();
newChat();
diagnostics();
