'use strict';

// 密钥、会话和报告仅保留在当前页面，不写浏览器存储。
const $ = id => document.getElementById(id);
const state = { key: '', kbId: '', kbs: [], conversationId: '', dataset: null, report: null, reportDataset: null, busy: 0 };
const MODES = ['FULL', 'NO_RERANK', 'VECTOR_ONLY', 'BM25_ONLY'];
const VIEW_NAMES = { knowledge: '知识库', chat: '知识问答', agent: 'Agent 助手', workflow: '工作流', eval: '效果评测', cache: '语义缓存' };
const STATUS_NAMES = { READY: '已就绪', FAILED: '失败', INTERRUPTED: '已中断，可恢复', UPLOADED: '已上传', PARSING: '解析中', CHUNKING: '切片中', EMBEDDING: '向量化中', INDEXING: '索引中', GENERATING: '生成中', RUNNING: '运行中', FINISHED: '已完成', SUCCEEDED: '成功', SKIPPED: '已跳过', PENDING: '等待执行' };
const STATUS_CLASS = { READY: 'ready', SUCCEEDED: 'ready', FINISHED: 'ready', FAILED: 'failed', INTERRUPTED: 'failed', RUNNING: 'running', GENERATING: 'running', SKIPPED: 'skipped' };

function node(tag, className, value) {
  const element = document.createElement(tag);
  if (className) element.className = className;
  if (value !== undefined && value !== null) element.textContent = String(value);
  return element;
}

function empty(container, icon, title, description) {
  const wrap = node('div', 'empty');
  const symbol = node('span', '', icon);
  symbol.setAttribute('aria-hidden', 'true');
  wrap.append(symbol, node('h3', '', title), node('p', '', description));
  container.replaceChildren(wrap);
}

function notice(message, error = false) {
  $('notice').textContent = message;
  $('notice').classList.toggle('error', error);
  $('notice').hidden = !message;
}

function badge(status) {
  return node('span', `pill ${STATUS_CLASS[status] || 'pending'}`, STATUS_NAMES[status] || status || '未知');
}

function locked(button, value) {
  button.dataset.locked = String(value);
  button.disabled = value;
}

async function busy(button, action) {
  const original = button.textContent;
  button.disabled = true;
  button.textContent = '处理中…';
  state.busy++;
  for (const control of ['kb-select', 'api-key', 'connect', 'clear-key']) $(control).disabled = true;
  try {
    await action();
  } catch (error) {
    notice(error.message || String(error), true);
  } finally {
    state.busy--;
    button.textContent = original;
    button.disabled = button.dataset.locked === 'true';
    for (const control of ['kb-select', 'api-key', 'connect', 'clear-key']) $(control).disabled = state.busy > 0;
  }
}

function requireKb() {
  if (!state.kbId) throw new Error('请先创建或选择一个知识库。');
  return `/v1/kb/${encodeURIComponent(state.kbId)}`;
}

async function responseError(response) {
  let message = `请求失败（HTTP ${response.status}）`;
  try {
    const data = await response.json();
    const detail = typeof data.error === 'object' ? data.error?.message : data.message || data.error;
    if (detail) message += `：${detail}`;
  } catch (_) { /* 非 JSON 错误仍展示实际 HTTP 状态。 */ }
  if (response.status === 401) message += '。请在顶部填写当前 RAG 服务配置的 Bearer Key，然后连接。';
  return new Error(message);
}

async function api(path, options = {}) {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), options.timeout || 180000);
  const headers = new Headers(options.headers || {});
  if (state.key) headers.set('Authorization', `Bearer ${state.key}`);
  let body = options.body;
  if (body !== undefined && !(body instanceof FormData)) {
    headers.set('Content-Type', 'application/json');
    body = JSON.stringify(body);
  }
  try {
    const response = await fetch(path, { method: options.method || 'GET', headers, body, signal: controller.signal, cache: 'no-store' });
    if (!response.ok) throw await responseError(response);
    return response.status === 204 ? null : await response.json();
  } catch (error) {
    if (error.name === 'AbortError') throw new Error('请求超时，请检查服务与模型连接；可稍后查询已提交的异步任务。');
    throw error;
  } finally {
    clearTimeout(timeout);
  }
}

function sleep(ms) { return new Promise(resolve => setTimeout(resolve, ms)); }

async function poll(path, onState, { success, timeout = 1800000 } = {}) {
  const deadline = Date.now() + timeout;
  while (Date.now() < deadline) {
    const result = await api(path, { timeout: 30000 });
    onState(result);
    if (result.status === 'FAILED') throw new Error(result.error || '任务失败，请检查服务日志。');
    if (success.includes(result.status)) return result;
    await sleep(1200);
  }
  throw new Error('任务仍未在等待时间内结束。任务可能继续运行，请稍后使用查询按钮查看状态。');
}

// POST SSE 用 fetch，以便携带 Bearer；按事件边界处理，兼容 UTF-8 跨网络分片。
async function stream(path, body, onEvent) {
  const controller = new AbortController();
  const timeout = setTimeout(() => controller.abort(), 300000);
  const headers = { 'Content-Type': 'application/json', Accept: 'text/event-stream' };
  if (state.key) headers.Authorization = `Bearer ${state.key}`;
  let reader;
  let completed = false;
  try {
    const response = await fetch(path, { method: 'POST', headers, body: JSON.stringify(body), signal: controller.signal });
    if (!response.ok) throw await responseError(response);
    if (!response.headers.get('content-type')?.includes('text/event-stream')) throw new Error('服务未返回事件流，请检查服务错误或改用非流式模式。');
    if (!response.body) throw new Error('当前浏览器无法读取响应流，请关闭流式选项后重试。');
    reader = response.body.getReader();
    const decoder = new TextDecoder();
    let buffer = '';
    function consume(frame) {
      let event = 'message';
      const data = [];
      for (const line of frame.split('\n')) {
        if (line.startsWith('event:')) event = line.slice(6).trim();
        if (line.startsWith('data:')) data.push(line.slice(5).replace(/^ /, ''));
      }
      if (!data.length) return;
      const payload = data.join('\n');
      if (payload.trim() === '[DONE]') { completed = true; return; }
      if (event === 'error') throw new Error(payload);
      onEvent(event, JSON.parse(payload));
    }
    while (true) {
      const part = await reader.read();
      buffer += decoder.decode(part.value || new Uint8Array(), { stream: !part.done });
      buffer = buffer.replace(/\r\n/g, '\n');
      let boundary;
      while ((boundary = buffer.indexOf('\n\n')) !== -1) {
        consume(buffer.slice(0, boundary));
        buffer = buffer.slice(boundary + 2);
      }
      if (completed) { await reader.cancel(); break; }
      if (part.done) {
        if (buffer.trim()) consume(buffer);
        break;
      }
    }
    if (!completed) throw new Error('连接已结束，但未收到完成标记；当前回答可能不完整。');
  } catch (error) {
    if (error.name === 'AbortError') throw new Error('模型响应超过 5 分钟，已停止等待。');
    throw error;
  } finally {
    clearTimeout(timeout);
    if (reader) reader.releaseLock();
  }
}

function showView(view) {
  for (const section of document.querySelectorAll('.view')) section.hidden = section.id !== `view-${view}`;
  for (const button of document.querySelectorAll('[data-view]')) {
    const selected = button.dataset.view === view;
    button.classList.toggle('active', selected);
    if (selected) button.setAttribute('aria-current', 'page'); else button.removeAttribute('aria-current');
  }
  $('current-view').textContent = VIEW_NAMES[view];
  if (view === 'cache') busy($('refresh-cache'), refreshCache);
}

function resetAgent() {
  state.conversationId = '';
  $('conversation-id').textContent = '尚未开始';
  empty($('agent-messages'), '✧', '新会话已准备好', '提问后将创建会话，并记录工具调用过程。');
}

function selectKb(id) {
  const changed = state.kbId !== id;
  state.kbId = id;
  $('kb-select').value = id;
  for (const button of document.querySelectorAll('.kb-card')) {
    const selected = button.dataset.kb === id;
    button.classList.toggle('selected', selected);
    button.setAttribute('aria-pressed', String(selected));
  }
  if (changed) {
    resetAgent();
    empty($('chat-messages'), '◫', '向当前知识库提问', '回答将基于这份知识库的实际检索结果，并展示来源。');
    state.dataset = null;
    state.report = null;
    $('dataset-status').textContent = '';
    $('eval-status').textContent = '';
    $('dataset-cases').replaceChildren(node('p', 'hint', '尚未加载当前知识库的数据集。'));
    renderReport(null);
    $('workflow-run-id').value = '';
    $('workflow-status').textContent = '尚未运行';
    $('workflow-nodes').replaceChildren();
    locked($('resume-workflow'), true);
  }
  $('docs-title').textContent = state.kbs.find(kb => kb.id === id)?.name || '知识库文档';
}

function renderKbs() {
  $('kb-count').textContent = state.kbs.length;
  $('kb-select').replaceChildren(new Option(state.kbs.length ? '请选择知识库' : '请先创建知识库', ''));
  const list = $('kb-list');
  list.replaceChildren();
  for (const kb of state.kbs) {
    $('kb-select').add(new Option(kb.name, kb.id));
    const button = node('button', 'kb-card');
    button.type = 'button';
    button.dataset.kb = kb.id;
    const info = node('span', 'kb-info');
    const created = new Date(kb.createdAt);
    info.append(node('strong', '', kb.name), node('small', '', Number.isNaN(created.getTime()) ? kb.id : `创建于 ${created.toLocaleDateString('zh-CN')}`));
    button.append(node('span', 'kb-icon', '▤'), info, node('span', 'arrow', '›'));
    button.addEventListener('click', () => {
      if (state.busy) return notice('请等待当前任务完成后再切换知识库。');
      selectKb(kb.id);
      busy($('refresh-docs'), refreshDocs);
    });
    list.append(button);
  }
  if (!state.kbs.length) empty(list, '▤', '从第一个知识库开始', '新建知识库后，上传文档即可开始问答。');
  selectKb(state.kbs.some(kb => kb.id === state.kbId) ? state.kbId : state.kbs[0]?.id || '');
}

async function loadKbs() {
  state.kbs = await api('/v1/kb');
  if (!Array.isArray(state.kbs)) throw new Error('知识库列表响应格式不正确，请确认前后端版本一致。');
  renderKbs();
  if (state.kbId) await refreshDocs();
}

function renderDocs(documents) {
  const list = $('document-list');
  list.replaceChildren();
  if (!documents.length) return empty(list, '↥', '知识库已准备好，添加第一份文档', '上传文件或在下方粘贴文本，入库完成后即可提问。');
  for (const doc of documents) {
    const row = node('div', 'document-row');
    const info = node('div', 'document-info');
    info.append(node('strong', '', doc.name), node('small', '', `${doc.chunkCount || 0} 个切片`));
    if (doc.error) info.append(node('p', 'document-error', doc.error));
    row.append(node('span', 'document-icon', '≡'), info, badge(doc.status));
    if (doc.status === 'FAILED') {
      const retry = node('button', 'button secondary', '重试入库');
      retry.type = 'button';
      const kbId = state.kbId;
      retry.addEventListener('click', () => busy(retry, async () => {
        const path = `/v1/kb/${encodeURIComponent(kbId)}/documents/${encodeURIComponent(doc.id)}/retry`;
        const retried = await api(path, { method: 'POST', body: {} });
        await waitDocument(`/v1/kb/${encodeURIComponent(kbId)}`, retried);
        await refreshDocs();
        notice('文档已重新入库。');
      }));
      row.append(retry);
    }
    list.append(row);
  }
}

async function refreshDocs() {
  if (!state.kbId) return empty($('document-list'), '↥', '为知识库添加资料', '创建或选择知识库后，上传文件或粘贴文本。');
  const kb = await api(requireKb());
  renderDocs(kb.documents || []);
}

async function waitDocument(path, doc) {
  notice('文档已上传，正在建立索引。');
  const documentPath = `${path}/documents/${encodeURIComponent(doc.id)}`;
  try {
    await poll(documentPath, current => {
      $('ingest-status').textContent = `${current.name} · ${STATUS_NAMES[current.status] || current.status}${current.error ? `：${current.error}` : ''}`;
    }, { success: ['READY'], timeout: 300000 });
    await refreshDocs();
    notice('文档入库完成，现在可以在「知识问答」中提问。');
  } catch (error) {
    await refreshDocs().catch(() => {});
    throw error;
  }
}

function message(container, role, question = '') {
  if (container.querySelector('.empty')) container.replaceChildren();
  const row = node('article', `message ${role}`);
  const body = node('div', 'message-body');
  const label = node('div', 'message-label', role === 'user' ? '你' : 'AIHub');
  const content = node('div', 'message-text', question);
  const traces = node('div', 'trace-list');
  const sources = node('div', 'sources');
  body.append(label, traces, content, sources);
  row.append(node('span', 'avatar', role === 'user' ? '你' : '✧'), body);
  container.append(row);
  container.scrollTop = container.scrollHeight;
  return { row, label, content, traces, sources };
}

function renderSources(container, sources) {
  container.replaceChildren();
  for (const source of sources || []) {
    const details = node('details', 'source-card');
    details.append(node('summary', '', `[${source.n}] ${source.docName || '来源文档'}`), node('p', '', source.titlePath || ''), node('p', '', source.snippet || ''));
    container.append(details);
  }
}

function renderTrace(container, step) {
  const item = node('details', 'trace-card');
  item.append(node('summary', '', `第 ${step.round} 轮 · ${step.tool} · ${step.durationMs ?? 0}ms`), node('pre', '', `参数：${step.argsJson || '{}'}\n结果：${step.resultPreview || ''}`));
  container.append(item);
}

async function sendChat(agent) {
  const path = requireKb();
  const input = agent ? $('agent-question') : $('chat-question');
  const question = input.value.trim();
  if (!question) throw new Error('请输入问题或任务。');
  const container = agent ? $('agent-messages') : $('chat-messages');
  message(container, 'user', question);
  input.value = '';
  const reply = message(container, 'assistant', '正在思考…');
  let text = '';
  let sawAnswer = false;
  try {
    if (agent) {
      const payload = { kbId: state.kbId, question, conversationId: state.conversationId || null, stream: $('agent-stream').checked };
      const acceptResult = result => {
        state.conversationId = result.conversationId;
        $('conversation-id').textContent = state.conversationId;
        reply.content.textContent = result.answer || '模型未返回回答。';
        reply.traces.replaceChildren();
        for (const step of result.trace || []) renderTrace(reply.traces, step);
        sawAnswer = true;
      };
      if (payload.stream) {
        await stream('/v1/agent/chat', payload, (event, value) => {
          if (event === 'tool_result') {
            reply.content.textContent = '正在整理工具返回的信息…';
            renderTrace(reply.traces, value);
          }
          if (event === 'answer') acceptResult(value);
        });
      } else acceptResult(await api('/v1/agent/chat', { method: 'POST', body: payload }));
      if (!sawAnswer) throw new Error('Agent 流程结束，但未返回最终答案。');
    } else {
      const payload = { question, stream: $('chat-stream').checked };
      if (payload.stream) {
        await stream(`${path}/chat`, payload, (event, value) => {
          if (event === 'sources') renderSources(reply.sources, value);
          else {
            const delta = value.choices?.[0]?.delta?.content || '';
            text += delta;
            if (delta) reply.content.textContent = text;
          }
          container.scrollTop = container.scrollHeight;
        });
        if (!text) throw new Error('模型未返回答案正文。');
      } else {
        const result = await api(`${path}/chat`, { method: 'POST', body: payload });
        reply.content.textContent = result.answer || '模型未返回答案正文。';
        renderSources(reply.sources, result.sources);
      }
    }
    notice('');
  } catch (error) {
    reply.content.classList.add('error');
    reply.content.textContent = `${text ? `${text}\n\n` : ''}请求未完成：${error.message}`;
    throw error;
  } finally {
    container.scrollTop = container.scrollHeight;
  }
}

function workflowTemplate(rag) {
  if (rag && !state.kbId) throw new Error('请先选择知识库，再加载检索问答示例。');
  const nodes = [{ id: 'start', type: 'start', config: {} }];
  const edges = [];
  if (rag) {
    nodes.push({ id: 'retrieve', type: 'knowledge_retrieval', config: { kb_id: state.kbId, query_ref: '{{start.output}}', top_n: 3 } },
      { id: 'answer', type: 'llm', config: { model: 'qwen-plus', prompt_template: '请仅依据以下资料回答，引用时标注编号。资料不足时明确说明。\n资料：\n{{retrieve.output}}\n问题：{{start.output}}' } });
    edges.push({ from: 'start', to: 'retrieve' }, { from: 'retrieve', to: 'answer' });
  }
  const previous = rag ? 'answer' : 'start';
  nodes.push({ id: 'route', type: 'condition', config: { left: '{{start.output}}', op: 'contains', right: '告警', trueTarget: 'alarm', falseTarget: 'general' } },
    { id: 'alarm', type: 'template', config: { template: rag ? '告警处理建议：\n{{answer.output}}' : '已转入告警分支。问题：{{start.output}}' } },
    { id: 'general', type: 'template', config: { template: rag ? '一般问题答复：\n{{answer.output}}' : '已转入一般问题分支。问题：{{start.output}}' } });
  edges.push({ from: previous, to: 'route' }, { from: 'route', to: 'alarm' }, { from: 'route', to: 'general' });
  return { version: '1.0', nodes, edges };
}

function renderWorkflow(run) {
  $('workflow-run-id').value = run.id || $('workflow-run-id').value;
  const status = $('workflow-status');
  status.textContent = STATUS_NAMES[run.status] || run.status;
  status.className = `pill ${STATUS_CLASS[run.status] || 'neutral'}`;
  const container = $('workflow-nodes');
  container.replaceChildren();
  if (run.error) container.append(node('p', 'document-error', run.error));
  for (const [id, item] of Object.entries(run.nodeRuns || {})) {
    const card = node('section', 'node-card');
    const heading = node('div', 'node-title');
    const name = node('div');
    name.append(node('strong', '', id), node('small', '', `${item.type} · 尝试 ${item.attempt || 0} 次`));
    heading.append(name, badge(item.status));
    card.append(heading);
    if (item.output !== null && item.output !== undefined) card.append(node('div', 'node-output', item.output));
    if (item.error) card.append(node('p', 'document-error', item.error));
    container.append(card);
  }
  locked($('resume-workflow'), !['FAILED', 'INTERRUPTED'].includes(run.status));
}

async function followWorkflow(id) {
  const path = `/v1/workflow/runs/${encodeURIComponent(id)}`;
  // 失败也是可显示的运行结果，不把整张轨迹隐藏成通用请求错误。
  const deadline = Date.now() + 600000;
  while (Date.now() < deadline) {
    const run = await api(path, { timeout: 30000 });
    renderWorkflow(run);
    if (run.status !== 'RUNNING') {
      notice(run.status === 'SUCCEEDED' ? '工作流执行成功。'
        : run.status === 'INTERRUPTED' ? '工作流因服务重启而中断，可点击恢复继续执行。'
        : `工作流执行失败：${run.error || '请查看节点明细'}`, run.status === 'FAILED');
      return;
    }
    await sleep(1000);
  }
  throw new Error('工作流仍在运行，已停止自动查询；可使用运行 ID 继续查询。');
}

function readDsl() {
  try { return JSON.parse($('workflow-dsl').value); }
  catch (_) { throw new Error('DSL 不是有效 JSON，请检查引号、逗号和括号。'); }
}

function renderDataset(dataset) {
  state.dataset = dataset;
  const cases = dataset.cases || [];
  $('dataset-status').textContent = `${STATUS_NAMES[dataset.status] || dataset.status} · ${cases.length} / ${dataset.targetSize ?? '—'} 条${dataset.error ? ` · ${dataset.error}` : ''}`;
  const container = $('dataset-cases');
  container.replaceChildren();
  for (const [index, item] of cases.entries()) {
    const card = node('article', 'case-card');
    card.append(node('strong', '', `${index + 1}. ${item.question}`), node('p', '', `标准答案：${item.goldenAnswer || '未提供'}`), node('code', '', `来源：${(item.goldenChunkIds || []).join(', ')}`));
    container.append(card);
  }
  if (!cases.length) container.append(node('p', 'hint', '当前没有有效评测用例。'));
}

function percentage(value) { return typeof value === 'number' && Number.isFinite(value) ? `${(value * 100).toFixed(1)}%` : '未测'; }
function decimal(value) { return typeof value === 'number' && Number.isFinite(value) ? value.toFixed(3) : '未测'; }

function renderReport(run, dataset = null) {
  state.report = run;
  state.reportDataset = run ? dataset : null;
  const tbody = $('eval-report');
  tbody.replaceChildren();
  locked($('download-report'), !run?.report);
  if (!run?.report) {
    const row = node('tr');
    const cell = node('td', 'table-empty', '运行评测后显示实际结果，未测量的指标显示「未测」。');
    cell.colSpan = 6;
    row.append(cell);
    tbody.append(row);
    $('report-note').textContent = '小样本不保证 FULL 必然领先。请人工抽检 QA，并检查 FULL 是否发生精排降级。';
    return;
  }
  for (const mode of MODES) {
    const report = run.report[mode];
    if (!report) continue;
    const row = node('tr');
    for (const value of [mode, percentage(report.recallAt5), decimal(report.mrr10), percentage(report.answerAccuracy), report.caseCount, `${report.rerankAppliedCount ?? '—'} / ${report.caseCount}`]) row.append(node('td', '', value));
    tbody.append(row);
  }
  const full = run.report.FULL;
  const degraded = full && full.rerankAppliedCount < full.caseCount;
  $('report-note').textContent = `运行 ID：${run.id}。${degraded ? 'FULL 发生精排降级，本结果不能作为完整精排收益的证明。' : '请结合样本规模和人工抽检判断质量，不预设模式提升结论。'}`;
}

async function refreshCache() {
  const stats = await api('/v1/cache/stats');
  const container = $('cache-metrics');
  container.replaceChildren();
  const metrics = [
    ['缓存状态', stats.enabled ? '已开启' : '已关闭', `相似度阈值 ${stats.similarityThreshold}`],
    ['命中率', percentage(stats.hitRate), '累计命中 /（命中 + 未命中）'],
    ['精确 / 语义命中', `${stats.exactHits} / ${stats.semanticHits}`, `未命中 ${stats.misses} 次`],
    ['当前条目', stats.size, `累计淘汰 ${stats.evictions} 条`]
  ];
  for (const [label, value, help] of metrics) {
    const card = node('div', 'metric card');
    card.append(node('span', '', label), node('strong', '', value), node('small', '', help));
    container.append(card);
  }
}

function bindForm(id, action) {
  $(id).addEventListener('submit', event => {
    event.preventDefault();
    busy(event.submitter || $(id).querySelector('[type="submit"]'), action);
  });
}

function bindButton(id, action) { $(id).addEventListener('click', () => busy($(id), action)); }

for (const button of document.querySelectorAll('[data-view]')) button.addEventListener('click', () => showView(button.dataset.view));
for (const button of document.querySelectorAll('[data-upload]')) button.addEventListener('click', () => {
  for (const tab of document.querySelectorAll('[data-upload]')) {
    tab.classList.toggle('selected', tab === button);
    tab.setAttribute('aria-pressed', String(tab === button));
  }
  $('upload-file-form').hidden = button.dataset.upload !== 'file';
  $('upload-text-form').hidden = button.dataset.upload !== 'text';
});

$('kb-select').addEventListener('change', () => { selectKb($('kb-select').value); busy($('refresh-docs'), refreshDocs); });
$('clear-key').addEventListener('click', () => {
  state.key = '';
  $('api-key').value = '';
  $('service-badge').textContent = '密钥已清除';
  $('service-badge').className = 'service-badge';
  notice('当前页面中的密钥已清除。');
});

bindButton('connect', async () => {
  state.key = $('api-key').value.trim();
  try {
    const health = await api('/actuator/health', { timeout: 10000 });
    await loadKbs();
    $('service-badge').textContent = health.status === 'UP' ? '服务已连接' : `服务状态 ${health.status}`;
    $('service-badge').className = 'service-badge connected';
    notice('工作空间已连接。选择知识库或新建一个开始使用。');
  } catch (error) {
    $('service-badge').textContent = '连接失败';
    $('service-badge').className = 'service-badge failed';
    throw error;
  }
});

bindForm('create-kb-form', async () => {
  const name = $('kb-name').value.trim();
  if (!name) throw new Error('请输入知识库名称。');
  const kb = await api('/v1/kb', { method: 'POST', body: { name } });
  state.kbId = '';
  await loadKbs();
  selectKb(kb.id);
  await refreshDocs();
  $('kb-name').value = '';
  notice(`知识库「${kb.name}」已创建，可以添加文档。`);
});

bindButton('refresh-docs', refreshDocs);
bindForm('upload-text-form', async () => {
  const path = requireKb();
  const title = $('doc-title').value.trim();
  const content = $('doc-content').value;
  if (!title || !content.trim()) throw new Error('请填写文档名称和内容。');
  const doc = await api(`${path}/documents/text`, { method: 'POST', body: { title, content } });
  await waitDocument(path, doc);
});
bindForm('upload-file-form', async () => {
  const path = requireKb();
  const file = $('document-file').files[0];
  if (!file) throw new Error('请先选择文件。');
  if (file.size > 20 * 1024 * 1024) throw new Error('文件超过 20MB，请缩小文件后重试。');
  const body = new FormData();
  body.append('file', file);
  const doc = await api(`${path}/documents`, { method: 'POST', body });
  await waitDocument(path, doc);
});
bindForm('chat-form', () => sendChat(false));
bindForm('agent-form', () => sendChat(true));
$('new-conversation').addEventListener('click', () => {
  if (state.busy) return notice('请等待当前任务结束后再新建会话。');
  resetAgent();
  notice('已开启新会话。');
});

bindButton('workflow-template', async () => { $('workflow-dsl').value = JSON.stringify(workflowTemplate(false), null, 2); $('workflow-validation').textContent = '已加载基础条件分支示例，无需调用模型。'; });
bindButton('workflow-rag-template', async () => { $('workflow-dsl').value = JSON.stringify(workflowTemplate(true), null, 2); $('workflow-validation').textContent = '已加载当前知识库的检索问答示例。'; });
bindButton('validate-workflow', async () => {
  const result = await api('/v1/workflow/validate', { method: 'POST', body: { dsl: readDsl() } });
  $('workflow-validation').textContent = result.valid ? '校验通过，可以运行。' : (result.errors || []).join('\n');
  notice(result.valid ? 'DSL 校验通过。' : 'DSL 校验未通过，请查看编辑器下方错误。', !result.valid);
});
bindButton('run-workflow', async () => {
  const result = await api('/v1/workflow/run', { method: 'POST', body: { dsl: readDsl(), inputs: { query: $('workflow-query').value } } });
  if (!result.runId) throw new Error('工作流提交未返回运行 ID。');
  $('workflow-run-id').value = result.runId;
  await followWorkflow(result.runId);
});
bindButton('load-workflow', async () => {
  const id = $('workflow-run-id').value.trim();
  if (!id) throw new Error('请输入运行 ID。');
  await followWorkflow(id);
});
bindButton('resume-workflow', async () => {
  const id = $('workflow-run-id').value.trim();
  if (!id) throw new Error('请输入运行 ID。');
  await api(`/v1/workflow/runs/${encodeURIComponent(id)}/resume`, { method: 'POST', body: {} });
  await followWorkflow(id);
});

bindButton('generate-dataset', async () => {
  const path = `${requireKb()}/eval/dataset`;
  await api(`${path}/generate`, { method: 'POST', body: { questionsPerChunk: Number($('questions-per-chunk').value) } });
  await poll(path, renderDataset, { success: ['READY'] });
  notice('评测集已生成。建议先抽检问题、标准答案与来源，再运行评测。');
});
bindButton('load-dataset', async () => {
  const path = `${requireKb()}/eval/dataset`;
  const dataset = await api(path);
  renderDataset(dataset);
  if (dataset.status === 'GENERATING') await poll(path, renderDataset, { success: ['READY'] });
});
bindButton('run-eval', async () => {
  const path = `${requireKb()}/eval`;
  const dataset = await api(`${path}/dataset`);
  if (dataset.status !== 'READY' || !dataset.cases?.length) throw new Error('请先生成有效且就绪的评测集。');
  renderDataset(dataset);
  const run = await api(`${path}/run`, { method: 'POST', body: { modes: MODES, judge: $('judge-enabled').checked } });
  $('eval-status').textContent = `运行中 · ${run.runId}`;
  const result = await poll(`${path}/runs/${encodeURIComponent(run.runId)}`, current => {
    $('eval-status').textContent = `${STATUS_NAMES[current.status] || current.status} · ${current.datasetSize} 条 · ${run.runId}${current.error ? ` · ${current.error}` : ''}`;
  }, { success: ['FINISHED'] });
  renderReport(result, dataset);
  notice('评测运行完成，以下为服务返回的实际指标。');
});
$('download-report').addEventListener('click', () => {
  if (!state.report?.report) return;
  const url = URL.createObjectURL(new Blob([JSON.stringify({ dataset: state.reportDataset, run: state.report }, null, 2)], { type: 'application/json' }));
  const link = node('a');
  link.href = url;
  link.download = `aihub-eval-${state.report.id}.json`;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
});
bindButton('refresh-cache', refreshCache);
bindButton('clear-cache', async () => {
  await api('/v1/cache', { method: 'DELETE' });
  await refreshCache();
  notice('缓存条目已清除，历史命中统计保留。');
});

$('workflow-dsl').value = JSON.stringify(workflowTemplate(false), null, 2);
$('footer-origin').textContent = window.location.host;
// 留空密钥可连接开发模式；鉴权失败仍可在顶部配置后重试。
$('connect').click();
