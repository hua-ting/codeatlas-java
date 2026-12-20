import { reasonLabels, reasonCode, summarizeCalls, filterCalls } from './trace-model.js';
const $ = (id) => document.getElementById(id);
const labels = { RESOLVED: '已解析', INFERRED: '推断', AMBIGUOUS: '歧义', UNRESOLVED: '未解析' };
let current = null;
let fileList = [];
let selection = 0;
let activeTrace = null;
let selectedSymbol = null;
let navigation = 0;
let searchRequest = 0;
let searchTimer;
let searchPage = null;
let viewRequest = 0;
let historyRequest = 0;
let historyPage = null;
let analyzing = false;
let taskRequest = 0;
let taskPollTimer = null;
let activeTaskId = null;
let taskListRequest = 0;
let compareRequest = 0;
let compareSourceRequest = 0;
let compareOptionsRequest = 0;
let compareOptionsPromise = null;
async function api(path, options) {
  const response = await fetch('/api/v1/repositories' + path, options);
  const data = await response.json();
  if (!response.ok) throw new Error(data.message || '请求失败，请检查服务日志。');
  return data;
}
function status(message, error = false) { $('status').textContent = message; $('status').className = error ? 'error' : ''; }
function element(tag, text, cls) { const el = document.createElement(tag); if (text !== undefined) el.textContent = text; if (cls) el.className = cls; return el; }
function svg(tag, attrs = {}, text) {
  const el = document.createElementNS('http://www.w3.org/2000/svg', tag);
  Object.entries(attrs).forEach(([key, value]) => el.setAttribute(key, value));
  if (text !== undefined) el.textContent = text;
  return el;
}
function safeAction(action) { return () => {
  const token = viewRequest;
  Promise.resolve().then(action).catch(error => { if (token === viewRequest) status(error.message, true); });
}; }
function clearView() {
  selection++; navigation++; searchRequest++; clearTimeout(searchTimer);
  current = null; fileList = []; activeTrace = null;
  setSearchEnabled(false); clearSearch(); selectMethod(null); clearImpact();
  $('symbol-query').value = ''; $('symbol-kind').value = 'ALL';
  for (const id of ['graph', 'source', 'trace', 'entries', 'diagnostics', 'dependencies', 'repositories']) $(id).replaceChildren();
  for (const id of ['snapshot', 'nodes', 'calls', 'uncertain']) $(id).textContent = '—';
  $('snapshot').removeAttribute('title');
  $('files').replaceChildren(element('option', '选择源码文件'));
  $('files').disabled = true; $('reset').disabled = true;
  $('reason-filter').replaceChildren(element('option', '全部原因')); $('reason-filter').disabled = true;
  $('range').textContent = '固定快照'; $('trace-summary').textContent = '打开快照后显示调用关系。';
  $('diagnostic-title').textContent = '分析边界与诊断';
  $('dependency-title').textContent = '本次分析的依赖 · 0';
  $('repository-title').textContent = 'Repository 与实体 · 0';
}
function snapshotUrl(id) {
  const url = new URL(location.href);
  if (id) url.searchParams.set('snapshot', id); else url.searchParams.delete('snapshot');
  url.searchParams.delete('task');
  return url;
}
function updateAddress(id) {
  const url = snapshotUrl(id);
  if (url.href !== location.href) window.history.pushState(null, '', url);
}
$('analyze').addEventListener('submit', async (event) => {
  event.preventDefault();
  if (analyzing) return;
  analyzing = true; $('submit').disabled = true;
  clearTimeout(taskPollTimer); activeTaskId = null; taskRequest++;
  const token = ++viewRequest;
  clearView(); updateAddress(null);
  status('正在提交分析任务…');
  try {
    const dependencyPaths = $('dependency-paths').value.split(/\r?\n/).map(path => path.trim()).filter(Boolean);
    const task = await api('/tasks', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ sourcePath: $('path').value, dependencyPaths }) });
    if (token === viewRequest) { setTaskAddress(task.id); await watchTask(task.id); }
  } catch (error) { if (token === viewRequest) status(error.message, true); }
  finally { analyzing = false; $('submit').disabled = false; setSearchEnabled(!!current); }
});
function setTaskAddress(id) {
  const url = new URL(location.href); url.searchParams.delete('snapshot');
  if (id) url.searchParams.set('task', id); else url.searchParams.delete('task');
  if (url.href !== location.href) history.pushState(null, '', url);
}
const taskStages = { QUEUED: '排队中', WAITING_ANALYZER: '等待分析器', VALIDATING: '检查路径', SCANNING: '扫描源码', DEPENDENCIES: '加载依赖', PARSING: '解析代码', SAVING: '保存快照', LOADING_SNAPSHOT: '读取已有快照', COMPLETED: '已完成' };
function taskLabel(task) { return taskStages[task.stage] || task.stage || task.status; }
function renderTask(task) {
  const row = element('article', undefined, 'task-item'); row.dataset.task = task.id;
  const heading = element('strong', task.status === 'SUCCEEDED' ? '分析完成' : task.status === 'FAILED' ? '分析失败' : taskLabel(task));
  row.append(heading, element('p', task.sourcePath + ' · ' + new Date(task.updatedAt).toLocaleString()));
  if (task.status === 'FAILED') row.append(element('p', (task.errorCode || 'ERROR') + '：' + (task.message || '任务失败')));
  if (task.status === 'SUCCEEDED') row.append(element('p', '快照 ' + task.snapshotId.slice(0, 12)));
  if (task.status === 'FAILED') { const retry = element('button', '重试', 'subtle'); retry.addEventListener('click', async () => { const token = viewRequest; retry.disabled = true; try { const next = await api('/tasks/' + task.id + '/retry', { method: 'POST' }); if (token === viewRequest) { setTaskAddress(next.id); await watchTask(next.id); } } catch (error) { if (token === viewRequest) status(error.message, true); } finally { retry.disabled = false; } }); row.append(retry); }
  if (['RUNNING', 'QUEUED'].includes(task.status)) { const follow = element('button', '查看进度', 'subtle'); follow.addEventListener('click', () => { setTaskAddress(task.id); watchTask(task.id); }); row.append(follow); }
  if (task.status === 'SUCCEEDED') { const open = element('button', '打开快照', 'subtle'); open.addEventListener('click', () => openSnapshot(task.snapshotId, true)); row.append(open); }
  $('task-list').append(row); return row;
}
async function refreshTasks() {
  const token = ++taskListRequest;
  try { const page = await api('/tasks?offset=0&limit=100'); if (token !== taskListRequest || activeTaskId) return;
    $('task-list').replaceChildren(); page.tasks.forEach(renderTask);
    $('task-summary').textContent = (page.total ? '共 ' + page.total + ' 个任务 · 最近 100 条；选择进行中任务查看进度。' : '暂无分析任务。') + (page.diagnostics.length ? ' ' + page.diagnostics.join('；') : '');
  } catch (error) { if (token === taskListRequest && !activeTaskId) $('task-summary').textContent = '读取任务失败：' + error.message; }
}
async function watchTask(id) {
  clearTimeout(taskPollTimer); activeTaskId = id; const token = ++taskRequest;
  ++viewRequest; clearView();
  $('task-summary').textContent = '正在恢复任务 ' + id.slice(0, 8) + '…';
  const poll = async () => {
    try { const task = await api('/tasks/' + id); if (token !== taskRequest || activeTaskId !== id) return;
      $('task-list').replaceChildren(); renderTask(task);
      $('task-summary').textContent = '任务 ' + id.slice(0, 8) + ' · ' + taskLabel(task) + (task.status === 'RUNNING' ? '，正在处理…' : '');
      if (task.status === 'SUCCEEDED') {
        refreshHistory();
        if (new URL(location.href).searchParams.get('task') === id) await openSnapshot(task.snapshotId, true);
        else { activeTaskId = null; status('分析任务已完成，快照 ' + task.snapshotId.slice(0, 12) + ' 已保存。'); }
        return;
      }
      if (task.status === 'FAILED') { activeTaskId = null; status('分析任务失败：' + (task.message || task.errorCode), true); refreshTasks(); return; }
      status('分析任务' + taskLabel(task) + '…'); taskPollTimer = setTimeout(poll, 900);
    } catch (error) { if (token === taskRequest) { $('task-summary').textContent = '任务读取失败：' + error.message + '；可点击刷新任务重试。'; } }
  };
  await poll();
}
$('task-refresh').addEventListener('click', async () => { await refreshTasks(); const id = new URL(location.href).searchParams.get('task'); if (id) await watchTask(id); });
$('task-archive').addEventListener('click', async () => {
  const keepRecent = Number($('task-archive-keep').value);
  if (!Number.isInteger(keepRecent) || keepRecent < 0 || keepRecent > 1000) { status('保留条数必须是 0–1000 的整数。', true); return; }
  if (!window.confirm('将把早于最近 ' + keepRecent + ' 条的已完成/失败任务记录和不可读记录移入 tasks/archive/ 归档目录（可移回恢复），进行中的任务不会被归档。确定继续？')) return;
  const button = $('task-archive'); button.disabled = true;
  try {
    const result = await api('/tasks/archive', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ keepRecent }) });
    status('已归档 ' + result.archivedTasks + ' 条任务记录和 ' + result.archivedUnreadable + ' 条不可读记录'
      + (result.archiveDirectory ? '，目录 tasks/' + result.archiveDirectory : '') + '；剩余 ' + result.remainingRecords + ' 条。');
    await refreshTasks();
  } catch (error) { status('归档任务失败：' + error.message, true); }
  finally { button.disabled = false; }
});
async function openSnapshot(id, push = false) {
  clearTimeout(taskPollTimer); activeTaskId = null; taskRequest++;
  const token = ++viewRequest;
  clearView();
  if (push) updateAddress(id);
  if (!id) { status('准备就绪，选择历史快照或分析仓库。'); return; }
  if (!/^[a-f0-9]{64}$/.test(id)) { status('快照 ID 无效，请从历史列表重新选择。', true); return; }
  status('正在打开固定快照…');
  try {
    const [graph, files] = await Promise.all([api('/' + id + '/graph'), api('/' + id + '/files')]);
    if (token !== viewRequest) return;
    selection++;
    current = graph; fileList = files;
    $('symbol-query').value = ''; $('symbol-kind').value = 'ALL';
    $('source').replaceChildren(element('div', '选择节点或源码文件查看证据。', 'empty'));
    $('range').textContent = '固定快照';
    $('snapshot').textContent = graph.snapshotId.slice(0, 12);
    $('snapshot').title = graph.snapshotId;
    $('nodes').textContent = graph.nodes.length;
    const calls = graph.edges.filter(edge => edge.kind === 'CALLS');
    $('calls').textContent = calls.length;
    $('uncertain').textContent = calls.filter(edge => edge.resolution !== 'RESOLVED').length;
    $('files').replaceChildren(element('option', '选择源码文件'));
    fileList.forEach(file => { const option = element('option', file.filePath); option.value = file.filePath; $('files').append(option); });
    $('files').disabled = false; $('reset').disabled = false;
    $('entries').replaceChildren();
    const entries = graph.nodes.filter(node => node.entryPoint);
    entries.forEach(node => { const button = element('button', node.name); button.title = node.id; button.addEventListener('click', safeAction(() => selectNode(node, true))); $('entries').append(button); });
    if (!entries.length) $('entries').append(element('p', '未识别到 HTTP 入口，可直接选择架构节点或文件。', 'hint'));
    $('diagnostics').replaceChildren(...graph.diagnostics.map(d => element('li', d)));
    $('diagnostic-title').textContent = '分析边界与诊断 · ' + graph.diagnostics.length;
    const dependencies = graph.dependencies || [];
    $('dependency-title').textContent = '本次分析的依赖 · ' + dependencies.length;
    $('dependencies').replaceChildren(...dependencies.map(d => element('li',
      d.name + ' · ' + d.classCount + ' 类 · SHA-256 ' + d.sha256 + (d.multiRelease ? ' · Multi-Release / Java 21' : ''))));
    if (!dependencies.length) $('dependencies').append(element('li', '未提供本地 JAR；当前使用源码和 JDK。'));
    renderRepositories(graph.repositories || []);
    renderGraph(graph); renderTrace(graph);
    setSearchEnabled(true);
    status('已完成 ' + graph.repositoryName + ' · 已打开快照 · 分析器 ' + graph.analyzerVersion + ' · 源码保存在固定快照中。');
    if (entries[0]) await selectNode(entries[0], true);
    else if (graph.nodes[0]) await selectNode(graph.nodes[0], false);
  } catch (error) {
    if (token === viewRequest) { clearView(); status('打开快照失败：' + error.message + ' 可从历史列表选择其他快照。', true); }
  }
}
async function refreshHistory(offset = 0) {
  const token = ++historyRequest;
  historyPage = null; $('history-prev').disabled = true; $('history-next').disabled = true;
  $('history-summary').textContent = '正在读取快照历史…';
  $('history-list').replaceChildren(); $('history-diagnostics').replaceChildren();
  try {
    const result = await api('/snapshots?' + new URLSearchParams({ offset, limit: 10 }));
    if (token !== historyRequest) return;
    if (result.total > 0 && offset >= result.total) { await refreshHistory(Math.floor((result.total - 1) / 10) * 10); return; }
    historyPage = result;
    $('history-summary').textContent = result.total ? '共 ' + result.total + ' 个快照 · 显示 ' + (offset + 1) + '–' + (offset + result.snapshots.length)
      + ' · 已知时间倒序，时间未知的记录按快照 ID 排列。' : '暂无可用快照，分析仓库后会出现在这里。';
    for (const item of result.snapshots) {
      const row = element('article', undefined, 'history-item');
      row.dataset.snapshot = item.snapshotId;
      const link = element('a', item.repositoryName + ' · ' + item.snapshotId.slice(0, 12), 'history-open');
      link.href = snapshotUrl(item.snapshotId).href;
      link.addEventListener('click', event => {
        if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
        event.preventDefault(); openSnapshot(item.snapshotId, true);
      });
      row.append(link, element('p', '分析时间：' + (item.createdAt ? new Date(item.createdAt).toLocaleString() : '未知')
        + ' · 分析器 ' + item.analyzerVersion + ' · ' + item.fileCount + ' 个文件 · ' + item.dependencyCount + ' 个依赖'));
      row.append(element('p', '来源：' + (item.sourcePath || '未知（旧快照不按仓库名称合并，请用快照 ID 区分）')));
      const archiveButton = element('button', '归档此快照', 'subtle');
      archiveButton.addEventListener('click', async () => {
        if (!window.confirm('归档快照 ' + item.snapshotId.slice(0, 12) + '？将移入数据目录的 archive/（可移回恢复）；引用它的已完成任务将无法打开该快照。')) return;
        archiveButton.disabled = true;
        try {
          const result = await api('/snapshots/' + item.snapshotId + '/archive', { method: 'POST' });
          const message = '已归档快照 ' + item.snapshotId.slice(0, 12) + ' 到 ' + result.archiveDirectory + '（含历史元数据：' + (result.metadataArchived ? '是' : '否') + '）。';
          const wasOpen = current?.snapshotId === item.snapshotId;
          await refreshHistory();
          if (wasOpen) await openSnapshot(null, true);
          status(message);
        } catch (error) { status('归档快照失败：' + error.message, true); }
        finally { archiveButton.disabled = false; }
      });
      row.append(archiveButton);
      row.title = item.snapshotId; $('history-list').append(row);
    }
    $('history-diagnostics').replaceChildren(...result.diagnostics.map(d => element('li', d)));
    $('history-prev').disabled = offset === 0; $('history-next').disabled = result.nextOffset == null;
    refreshCompareOptions();
  } catch (error) { if (token === historyRequest) $('history-summary').textContent = '读取历史失败：' + error.message + '，可以点击刷新重试。'; }
}
$('history-refresh').addEventListener('click', () => refreshHistory());
$('history-prev').addEventListener('click', () => { if (historyPage) refreshHistory(Math.max(0, historyPage.offset - historyPage.limit)); });
$('history-next').addEventListener('click', () => { if (historyPage?.nextOffset != null) refreshHistory(historyPage.nextOffset); });
const compareChangeLabels = { ADDED: '新增', REMOVED: '删除', MODIFIED: '已修改', CHANGED: '已变更' };
function compareOptionLabel(item) {
  return item.repositoryName + ' · ' + item.snapshotId.slice(0, 12) + ' · '
    + (item.createdAt ? new Date(item.createdAt).toLocaleString() : '时间未知') + ' · 分析器 ' + item.analyzerVersion;
}
function fillCompareSelect(select, items, preferred) {
  select.replaceChildren();
  if (!items.length) { select.append(element('option', '暂无快照')); select.disabled = true; return; }
  items.forEach(item => { const option = element('option', compareOptionLabel(item)); option.value = item.snapshotId; select.append(option); });
  if (preferred && items.some(item => item.snapshotId === preferred)) select.value = preferred;
  else if (preferred) { const option = element('option', '参数指定快照 · ' + preferred.slice(0, 12)); option.value = preferred; select.append(option); select.value = preferred; }
  select.disabled = false;
}
async function fetchAllSnapshots() {
  const items = []; let offset = 0;
  for (;;) {
    const page = await api('/snapshots?' + new URLSearchParams({ offset, limit: 100 }));
    items.push(...page.snapshots);
    if (page.nextOffset == null) break;
    offset = page.nextOffset;
  }
  return items;
}
function refreshCompareOptions() {
  if (compareOptionsPromise) return compareOptionsPromise;
  const token = ++compareOptionsRequest;
  compareOptionsPromise = (async () => {
    try {
      const items = await fetchAllSnapshots();
      if (token !== compareOptionsRequest) return items;
      const url = new URL(location.href);
      const valid = value => value && /^[a-f0-9]{64}$/.test(value) ? value : null;
      const basePreferred = valid(url.searchParams.get('compareBase'));
      const targetPreferred = valid(url.searchParams.get('compareTarget'));
      const previousBase = valid($('compare-base').value);
      const previousTarget = valid($('compare-target').value);
      fillCompareSelect($('compare-base'), items, basePreferred || (previousBase && items.some(item => item.snapshotId === previousBase) ? previousBase : null));
      fillCompareSelect($('compare-target'), items, targetPreferred || (previousTarget && items.some(item => item.snapshotId === previousTarget) ? previousTarget : null));
      if (!basePreferred && !targetPreferred && !previousBase && !previousTarget && items.length >= 2) {
        $('compare-base').value = items[1].snapshotId; $('compare-target').value = items[0].snapshotId;
      }
      $('compare-run').disabled = items.length === 0;
      return items;
    } catch (error) {
      if (token === compareOptionsRequest) $('compare-summary').textContent = '读取可选快照失败：' + error.message;
      return [];
    } finally {
      compareOptionsPromise = null;
    }
  })();
  return compareOptionsPromise;
}
function clearCompareResults(summaryText) {
  compareRequest++; compareSourceRequest++;
  $('compare-results').replaceChildren(); $('compare-diagnostics').replaceChildren(); $('compare-source').replaceChildren();
  if (summaryText) $('compare-summary').textContent = summaryText;
}
function updateCompareAddress(base, target, push) {
  const url = new URL(location.href);
  url.searchParams.set('compareBase', base); url.searchParams.set('compareTarget', target);
  if (push && url.href !== location.href) history.pushState(null, '', url);
}
function renderCompareImpact(container, label, impact) {
  if (!impact) return;
  const block = element('div', undefined, 'compare-impact');
  block.append(element('p', label + '静态入口候选'));
  if (!impact.available) block.append(element('p', '不可用：' + (impact.unavailableReason || '未知原因')));
  else {
    if (!impact.entryPaths.length) block.append(element('p', '未发现 HTTP 入口候选；这不代表没有影响。'));
    for (const path of impact.entryPaths) {
      const chain = path.edges.length
        ? path.edges.map(edge => edge.source.split('::').pop() + ' → ' + edge.target.split('::').pop() + ' [' + (labels[edge.resolution] || edge.resolution) + ']').join('；')
        : '入口本身';
      block.append(element('p', '入口 ' + path.entry.id.split('::').pop() + '：' + chain));
    }
    if (impact.truncated) block.append(element('p', '结果已截断：' + impact.limits.join('、')));
  }
  container.append(block);
}
async function showCompareSource(snapshotId, path, lineCount, sideLabel) {
  const token = ++compareSourceRequest;
  const end = Math.max(1, Math.min(lineCount || 500, 500));
  try {
    const result = await api('/' + snapshotId + '/source?' + new URLSearchParams({ filePath: path, startLine: 1, endLine: end }));
    if (token !== compareSourceRequest) return;
    const box = $('compare-source');
    box.replaceChildren(element('p', sideLabel + '源码 · ' + path + ' · 快照 ' + snapshotId.slice(0, 12) + ' · L' + result.startLine + '–' + result.endLine, 'compare-item'),
      element('pre', result.content, 'compare-source-text'));
  } catch (error) { if (token === compareSourceRequest) $('compare-summary').textContent = '读取对比源码失败：' + error.message; }
}
function renderCompare(result) {
  const refText = ref => ref.repositoryName + ' · ' + ref.snapshotId.slice(0, 12) + '（分析器 ' + ref.analyzerVersion + '）';
  $('compare-summary').textContent = (result.sameSnapshot ? '同一快照：没有变化。' : refText(result.base) + ' → ' + refText(result.target))
    + ' · ' + (result.comparable ? '分析器版本一致。' : '分析器版本不同，方法匹配可能不可靠，详见下方提示。');
  $('compare-diagnostics').replaceChildren(...result.diagnostics.map(d => element('li', d)));
  const box = $('compare-results'); box.replaceChildren();
  const counts = element('div', undefined, 'compare-item');
  counts.append(element('p', '文件：新增 ' + result.files.added + ' · 删除 ' + result.files.removed + ' · 已修改 ' + result.files.modified + ' · 未变化 ' + result.files.unchanged));
  counts.append(element('p', '类型：新增 ' + result.symbols.typesAdded + ' · 删除 ' + result.symbols.typesRemoved + ' · 已变更 ' + result.symbols.typesChanged + ' · 未变化 ' + result.symbols.typesUnchanged));
  counts.append(element('p', '方法：新增 ' + result.symbols.methodsAdded + ' · 删除 ' + result.symbols.methodsRemoved + ' · 已变更 ' + result.symbols.methodsChanged + ' · 未变化 ' + result.symbols.methodsUnchanged + ' · 追踪深度 ' + result.depth + ' 层'));
  box.append(counts);
  const fileShown = result.fileChanges.slice(0, 200);
  if (result.fileChanges.length) {
    box.append(element('div', '文件变化（显示 ' + fileShown.length + '/' + result.fileChanges.length + '）', 'compare-item'));
    for (const file of fileShown) {
      const item = element('div', undefined, 'compare-item');
      const head = element('p');
      head.append(element('strong', file.path + ' '), element('span', compareChangeLabels[file.change] || file.change, 'compare-change compare-' + file.change.toLowerCase()));
      item.append(head, element('p', '行数：' + (file.baseLineCount ?? '—') + ' → ' + (file.targetLineCount ?? '—')
        + (file.baseSha256 ? ' · 基准指纹 ' + file.baseSha256.slice(0, 12) : '') + (file.targetSha256 ? ' · 目标指纹 ' + file.targetSha256.slice(0, 12) : '')));
      if (file.baseLineCount != null) { const b = element('button', '看基准源码', 'subtle'); b.addEventListener('click', () => showCompareSource(result.base.snapshotId, file.path, file.baseLineCount, '基准')); item.append(b); }
      if (file.targetLineCount != null) { const b = element('button', '看目标源码', 'subtle'); b.addEventListener('click', () => showCompareSource(result.target.snapshotId, file.path, file.targetLineCount, '目标')); item.append(b); }
      box.append(item);
    }
  }
  const symbolShown = result.symbolChanges.slice(0, 200);
  if (result.symbolChanges.length) {
    box.append(element('div', '符号变化（显示 ' + symbolShown.length + '/' + result.symbolChanges.length + '）', 'compare-item'));
    for (const change of symbolShown) {
      const item = element('div', undefined, 'compare-item');
      const head = element('p');
      head.append(element('strong', change.key + ' '), element('span', (change.kind === 'METHOD' ? '方法' : '类型') + ' · ' + (compareChangeLabels[change.change] || change.change), 'compare-change compare-' + change.change.toLowerCase()));
      item.append(head);
      const where = [];
      if (change.baseFilePath) where.push('基准 ' + change.baseFilePath + ':' + change.baseStartLine + '-' + change.baseEndLine);
      if (change.targetFilePath) where.push('目标 ' + change.targetFilePath + ':' + change.targetStartLine + '-' + change.targetEndLine);
      if (where.length) item.append(element('p', where.join(' → ')));
      renderCompareImpact(item, '基准（旧）：', change.baseImpact);
      renderCompareImpact(item, '目标（新）：', change.targetImpact);
      box.append(item);
    }
  }
  if (!result.fileChanges.length && !result.symbolChanges.length) box.append(element('div', '没有检测到文件或符号变化。', 'compare-item'));
  if (result.uncertain.length) {
    const item = element('div', undefined, 'compare-item');
    item.append(element('strong', '不确定项（未自动归类，不猜测）'));
    item.append(element('ul', undefined));
    result.uncertain.forEach(text => item.lastChild.append(element('li', text)));
    box.append(item);
  }
}
async function runCompare(push = true) {
  const base = $('compare-base').value, target = $('compare-target').value;
  if (!/^[a-f0-9]{64}$/.test(base) || !/^[a-f0-9]{64}$/.test(target)) { $('compare-summary').textContent = '请选择基准与目标快照后比较。'; return; }
  const token = ++compareRequest;
  updateCompareAddress(base, target, push);
  $('compare-summary').textContent = '正在比较快照…';
  $('compare-results').replaceChildren(); $('compare-diagnostics').replaceChildren(); $('compare-source').replaceChildren();
  try {
    const result = await api('/compare?' + new URLSearchParams({ base, target, depth: $('compare-depth').value }));
    if (token !== compareRequest) return;
    renderCompare(result);
  } catch (error) { if (token === compareRequest) $('compare-summary').textContent = '比较失败：' + error.message; }
}
async function syncCompareFromUrl() {
  const url = new URL(location.href);
  const base = url.searchParams.get('compareBase'), target = url.searchParams.get('compareTarget');
  if (!base || !target) { clearCompareResults('选择基准与目标快照；只读取已有快照，不重新分析原目录。'); return; }
  await refreshCompareOptions();
  $('compare-base').value = base; $('compare-target').value = target;
  await runCompare(false);
}
$('compare-run').addEventListener('click', () => runCompare(true));
$('compare-base').addEventListener('change', () => runCompare(true));
$('compare-target').addEventListener('change', () => runCompare(true));
$('compare-depth').addEventListener('change', () => runCompare(false));
window.addEventListener('popstate', () => { const url = new URL(location.href); syncCompareFromUrl(); if (url.searchParams.has('task')) watchTask(url.searchParams.get('task')); else openSnapshot(url.searchParams.get('snapshot')); });
$('files').addEventListener('change', safeAction(async () => {
  const file = fileList.find(f => f.filePath === $('files').value);
  if (file) await showSource(file.filePath, 1, Math.min(file.lineCount, 500), false);
}));
$('reset').addEventListener('click', () => { if (current) { selection++; navigation++; selectMethod(null); clearImpact(); renderGraph(current); renderTrace(current); } });
$('reason-filter').addEventListener('change', () => { if (activeTrace) renderTrace(activeTrace); });
async function showSource(path, start, end, highlight = true) {
  if (!current) return false;
  const token = ++selection;
  const snapshotId = current.snapshotId;
  const file = fileList.find(f => f.filePath === path);
  const from = Math.max(1, start - (highlight ? 3 : 0));
  const to = Math.min(file ? file.lineCount : end, from + 499, end + (highlight ? 3 : 0));
  const result = await api('/' + snapshotId + '/source?' + new URLSearchParams({ filePath: path, startLine: from, endLine: to }));
  if (token !== selection || current.snapshotId !== snapshotId) return false;
  $('files').value = path;
  $('range').textContent = 'L' + result.startLine + '–' + result.endLine;
  $('source').replaceChildren();
  result.content.split(/\r?\n/).forEach((text, i) => {
    const number = result.startLine + i;
    const row = element('div', undefined, 'code-line' + (highlight && number >= start && number <= end ? ' highlight' : ''));
    row.append(element('span', number, 'number'), element('span', text || ' '));
    $('source').append(row);
  });
  $('source').scrollTop = 0;
  return true;
}
async function selectNode(node, trace) {
  if (!current) return false;
  const id = current.snapshotId;
  const navigationToken = ++navigation;
  selectMethod(node); clearImpact();
  if (!await showSource(node.filePath, node.startLine, node.endLine)) return false;
  if (current.snapshotId !== id || navigation !== navigationToken) return false;
  if (trace && node.kind === 'METHOD') {
    await navigateMethod('outgoing');
  }
  return true;
}
function renderGraph(graph) {
  const allNodes = new Map(current.nodes.map(node => [node.id, node]));
  const included = new Set(graph.nodes.map(node => node.owner));
  const classes = current.nodes.filter(node => node.kind !== 'METHOD' && included.has(node.id));
  const groups = [['API', '接口入口'], ['SERVICE', '业务服务'], ['DATA', '数据访问'], ['OTHER', '其他类型']];
  const width = Math.max(440, $('graph').clientWidth);
  const columnWidth = width / 2;
  const positions = new Map();
  let y = 42;
  const root = svg('svg', { width, role: 'img', 'aria-label': '类级架构图，选择节点查看源码' });
  for (const [layer, title] of groups) {
    const members = classes.filter(node => layer === 'OTHER' ? !['API', 'SERVICE', 'DATA'].includes(node.layer) : node.layer === layer);
    if (!members.length) continue;
    root.append(svg('text', { x: 16, y: y - 12, fill: '#8a9da5' }, title.toUpperCase()));
    members.slice(0, 100).forEach((node, index) => positions.set(node.id, { x: 16 + (index % 2) * columnWidth, y: y + Math.floor(index / 2) * 57 }));
    y += Math.ceil(Math.min(members.length, 100) / 2) * 57 + 32;
  }
  root.setAttribute('height', Math.max(300, y));
  const drawn = new Set();
  graph.edges.filter(edge => edge.target && edge.kind === 'CALLS').forEach(edge => {
    const source = allNodes.get(edge.source), target = allNodes.get(edge.target);
    if (!source || !target || source.owner === target.owner) return;
    const a = positions.get(source.owner), b = positions.get(target.owner);
    if (!a || !b) return;
    const key = source.owner + target.owner + edge.resolution;
    if (drawn.has(key)) return; drawn.add(key);
    const color = edge.resolution === 'INFERRED' ? '#56a995' : edge.resolution === 'AMBIGUOUS' ? '#c89a50' : '#adbfca';
    root.append(svg('path', { d: 'M' + (a.x + 82) + ',' + (a.y + 36) + ' C' + (a.x + 82) + ',' + (a.y + 65) + ' ' + (b.x + 82) + ',' + (b.y - 30) + ' ' + (b.x + 82) + ',' + b.y, stroke: color, fill: 'none', 'stroke-width': 1.4, 'stroke-dasharray': edge.resolution === 'RESOLVED' ? '' : '4 3' }));
  });
  classes.forEach(node => {
    const p = positions.get(node.id); if (!p) return;
    const group = svg('g', { class: 'node', tabindex: 0, role: 'button', 'aria-label': '查看 ' + node.name });
    group.append(svg('rect', { x: p.x, y: p.y, width: columnWidth - 29, height: 36, rx: 6, fill: '#ffffff', stroke: '#c9dbd8' }));
    group.append(svg('text', { x: p.x + 10, y: p.y + 22 }, node.name.length > 24 ? node.name.slice(0, 22) + '…' : node.name));
    group.append(svg('title', {}, node.id));
    const action = safeAction(() => selectNode(node, false));
    group.addEventListener('click', action); group.addEventListener('keydown', e => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); action(); } });
    root.append(group);
  });
  $('graph').replaceChildren(root);
  if (classes.length > positions.size) $('graph').append(element('p', '图中仅展示每层前 100 个类，请从 HTTP 入口缩小范围。', 'hint'));
}
function renderTrace(graph) {
  activeTrace = graph;
  $('diagnostics').replaceChildren(...graph.diagnostics.map(d => element('li', d)));
  $('diagnostic-title').textContent = '分析边界与诊断 · ' + graph.diagnostics.length;
  const nodes = new Map(current.nodes.map(n => [n.id, n]));
  $('trace').replaceChildren();
  const summary = summarizeCalls(graph.edges);
  const selected = $('reason-filter').value;
  const all = element('option', '全部原因'); all.value = '';
  $('reason-filter').replaceChildren(all);
  [...summary.reasons].sort(([a], [b]) => a.localeCompare(b)).forEach(([code, count]) => {
    const option = element('option', (reasonLabels[code] || code) + ' · ' + count + ' 条关系');
    option.value = code; $('reason-filter').append(option);
  });
  $('reason-filter').value = summary.reasons.has(selected) ? selected : '';
  $('reason-filter').disabled = !summary.calls.length;
  const edges = filterCalls(graph.edges, $('reason-filter').value);
  $('trace-summary').textContent = '当前范围：' + summary.siteCount + ' 个调用位置 / ' + summary.calls.length
    + ' 条关系 · 筛选后 ' + edges.length + ' 条（统计不代表准确率）';
  edges.slice(0, 100).forEach(edge => {
    const block = element('div', undefined, 'edge');
    const head = element('div', undefined, 'edge-head');
    const target = nodes.get(edge.target);
    const title = element('button', edge.expression);
    const sourceAction = safeAction(() => showSource(edge.filePath, edge.callLine, edge.callEndLine || edge.callLine));
    title.addEventListener('click', sourceAction);
    head.append(title, element('span', labels[edge.resolution], 'tag ' + edge.resolution.toLowerCase()));
    const code = reasonCode(edge);
    const category = element('p', reasonLabels[code] || code); category.title = code;
    const origin = element('p', '调用方：' + (nodes.get(edge.source)?.id.split('::').pop() || edge.source));
    const location = element('button', '调用位置：' + edge.filePath + ':' + edge.callLine + ':' + (edge.callColumn || 1));
    location.addEventListener('click', sourceAction);
    block.append(head, category, origin, location);
    if (edge.declaredSignature) block.append(element('p', '声明签名：' + edge.declaredSignature));
    if (edge.declarationOrigin) block.append(element('p', '声明来源：' + edge.declarationOrigin));
    if (edge.dataAccess) renderDataAccess(block, edge.dataAccess);
    if (edge.mapperAccess) renderMapperAccess(block, edge.mapperAccess);
    if (target) {
      const destination = element('button', '目标源码：' + target.id.split('::').pop());
      destination.addEventListener('click', safeAction(() => selectNode(target, false)));
      const row = element('p'); row.append(destination); block.append(row);
    } else block.append(element('p', '该关系没有可跳转的项目内目标'));
    block.append(element('p', edge.reason));
    $('trace').append(block);
  });
  if (!edges.length) $('trace').append(element('p', '当前范围内没有可展示的方法调用。', 'hint'));
  if (edges.length > 100) $('trace').append(element('p', '已显示前 100 条关系，请选择入口缩小范围。', 'hint'));
}

function setSearchEnabled(enabled) {
  for (const id of ['symbol-query', 'symbol-kind', 'search-submit']) $(id).disabled = !enabled;
}
function clearSearch() {
  searchPage = null;
  $('search-results').replaceChildren();
  $('search-prev').disabled = true; $('search-next').disabled = true;
  $('search-summary').textContent = '输入名称或签名搜索当前快照；不区分大小写。';
}
async function searchSymbols(offset = 0) {
  const token = ++searchRequest;
  clearTimeout(searchTimer);
  if (!current) return;
  const id = current.snapshotId;
  const query = $('symbol-query').value.trim();
  const kind = $('symbol-kind').value;
  clearSearch();
  if (!query) return;
  $('search-summary').textContent = '正在搜索…';
  try {
    const result = await api('/' + id + '/symbols?' + new URLSearchParams({ query, kind, offset, limit: 20 }));
    if (token !== searchRequest || current.snapshotId !== id) return;
    searchPage = result;
    $('search-summary').textContent = result.total ? '共 ' + result.total + ' 项 · 显示 ' + (result.offset + 1) + '–' + (result.offset + result.symbols.length) : '当前快照没有匹配符号。';
    for (const node of result.symbols) {
      const row = element('div', undefined, 'symbol-result');
      const title = element('button', node.id.split('::').pop(), 'symbol-link');
      title.addEventListener('click', safeAction(() => selectNode(node, false)));
      row.append(title, element('p', node.kind + ' · ' + node.filePath + ':' + node.startLine));
      if (node.kind === 'METHOD') {
        const callers = element('button', '谁调用它', 'subtle result-callers');
        callers.addEventListener('click', safeAction(async () => {
          if (await selectNode(node, false) && current?.snapshotId === id && selectedSymbol?.id === node.id) await navigateMethod('incoming');
        }));
        row.append(callers);
      }
      $('search-results').append(row);
    }
    $('search-prev').disabled = result.offset === 0;
    $('search-next').disabled = result.nextOffset == null;
  } catch (error) {
    if (token === searchRequest && current?.snapshotId === id) $('search-summary').textContent = '搜索失败：' + error.message;
  }
}
$('symbol-search').addEventListener('submit', event => { event.preventDefault(); searchSymbols(); });
$('symbol-query').addEventListener('input', () => {
  searchRequest++; clearTimeout(searchTimer); clearSearch();
  searchTimer = setTimeout(() => searchSymbols(), 250);
});
$('symbol-kind').addEventListener('change', () => searchSymbols());
$('search-next').addEventListener('click', () => { if (searchPage?.nextOffset != null) searchSymbols(searchPage.nextOffset); });
$('search-prev').addEventListener('click', () => { if (searchPage) searchSymbols(Math.max(0, searchPage.offset - searchPage.limit)); });
function selectMethod(node) {
  selectedSymbol = node;
  $('selected-symbol').textContent = node ? node.id.split('::').pop() : '选择搜索结果或方法，查看调用者。';
  $('show-callers').disabled = $('show-callees').disabled = !node || node.kind !== 'METHOD';
}
function clearImpact() {
  $('impact-entries').replaceChildren();
  $('navigation-summary').textContent = '反向追踪保留推断和歧义，只列出静态影响候选。';
}
async function navigateMethod(direction) {
  if (!current || !selectedSymbol || selectedSymbol.kind !== 'METHOD') return;
  const token = ++navigation, id = current.snapshotId, node = selectedSymbol;
  const depth = Number($('trace-depth').value);
  clearImpact();
  $('navigation-summary').textContent = '正在追踪 ' + node.name + '…';
  try {
    const result = await api('/' + id + (direction === 'incoming' ? '/callers?' : '/trace?') + new URLSearchParams({ symbolKey: node.id, depth }));
    if (token !== navigation || current.snapshotId !== id) return;
    const graph = direction === 'incoming' ? result.graph : result;
    $('reason-filter').value = '';
    renderGraph(graph); renderTrace(graph);
    if (direction === 'outgoing') {
      $('navigation-summary').textContent = '向下追踪 · ' + node.name + ' · 最多 ' + depth + ' 层';
      return;
    }
    const limits = { DEPTH_LIMIT: '达到深度限制', NODE_LIMIT: '达到 200 个节点上限', EDGE_LIMIT: '达到 500 条关系上限' };
    $('navigation-summary').textContent = '反向追踪 · ' + node.name + ' · 最多 ' + depth + ' 层 · '
      + result.entryPaths.length + ' 个静态入口候选'
      + (result.truncated ? ' · 结果未完整展开：' + result.limits.map(x => limits[x] || x).join('、') : '')
      + '。未知目标无法归入调用者；未发现入口不代表没有影响。';
    for (const path of result.entryPaths) {
      const detail = element('details', undefined, 'impact-path');
      detail.append(element('summary', path.entry.id.split('::').pop() + ' · ' + path.edges.length + ' 步证据路径'));
      detail.append(element('p', '每个入口展示一条最短证据路径；不是全部路径或运行时保证。'));
      if (!path.edges.length) detail.append(element('p', '当前方法本身是已识别入口。'));
      for (const edge of path.edges) {
        const line = element('p', edge.source.split('::').pop() + ' → ' + edge.target.split('::').pop()
          + ' · ' + (labels[edge.resolution] || edge.resolution) + ' · ' + (reasonLabels[edge.reasonCode] || edge.reasonCode));
        const button = element('button', edge.filePath + ':' + edge.callLine, 'evidence-link');
        button.addEventListener('click', safeAction(() => showSource(edge.filePath, edge.callLine, edge.callEndLine)));
        detail.append(line, button);
      }
      $('impact-entries').append(detail);
    }
  } catch (error) {
    if (token === navigation && current?.snapshotId === id) $('navigation-summary').textContent = '追踪失败：' + error.message;
  }
}
$('show-callers').addEventListener('click', () => navigateMethod('incoming'));
$('show-callees').addEventListener('click', () => navigateMethod('outgoing'));

function evidenceLinks(container, evidence) {
  (evidence || []).forEach(item => {
    const button = element('button', item.label + ' · ' + item.filePath + ':' + item.startLine, 'evidence-link');
    button.addEventListener('click', safeAction(() => showSource(item.filePath, item.startLine, item.endLine)));
    const row = element('p'); row.append(button); container.append(row);
  });
}
function renderDataAccess(container, access) {
  const block = element('section', undefined, 'data-access');
  const statuses = { DECLARED: '声明证据', INFERRED: '静态候选', UNSUPPORTED: '暂无法解释' };
  const operations = { READ: '读取', WRITE: '写入', DELETE: '删除', COUNT: '计数', EXISTS: '存在性检查', UNKNOWN: '操作未确定' };
  block.append(element('strong', '数据访问 · ' + (statuses[access.status] || access.status)),
    element('p', access.repositoryType),
    element('p', '实体：' + (access.entityType || '未确定') + ' · 主键类型：' + (access.idType || '未确定')),
    element('p', '操作类别：' + (operations[access.operation] || access.operation)),
    element('p', access.summary));
  const operators = { Equals: '等于', StartingWith: '开头匹配', EndingWith: '结尾匹配', Containing: '包含',
    GreaterThan: '大于', LessThan: '小于', IsNull: '为空', IsNotNull: '非空', True: '为真', False: '为假' };
  (access.conditions || []).forEach((condition, index) => {
    block.append(element('p', (index ? 'AND ' : '') + condition.property + ' ' + (operators[condition.operator] || condition.operator)
      + (condition.parameterIndex >= 0 ? ' · 方法参数 #' + (condition.parameterIndex + 1) : '')
      + (condition.ignoreCase ? ' · 忽略大小写' : '')));
  });
  if (access.queryText != null) {
    block.append(element('p', access.queryLanguage + ' · 注解原文'), element('pre', access.queryText, 'query-text'));
  }
  const detail = element('details');
  detail.append(element('summary', '查看数据访问证据 · ' + (access.evidence || []).length));
  evidenceLinks(detail, access.evidence);
  (access.diagnostics || []).forEach(code => detail.append(element('p', code)));
  block.append(detail); container.append(block);
}
function renderRepositories(repositories) {
  $('repository-title').textContent = 'Repository 与实体 · ' + repositories.length;
  $('repositories').replaceChildren();
  repositories.forEach(repo => {
    const row = element('li', repo.repositoryType + ' → ' + (repo.entityType || '实体未确定')
      + ' · 主键类型：' + (repo.idType || '未确定'));
    evidenceLinks(row, repo.evidence);
    (repo.diagnostics || []).forEach(message => row.append(element('p', message)));
    $('repositories').append(row);
  });
  if (!repositories.length) $('repositories').append(element('li', '当前快照未识别到 Spring Data Repository。'));
}

function renderMapperAccess(container, access) {
  const block = element('section', undefined, 'data-access mapper-access');
  block.append(element('strong', 'MyBatis XML · ' + (access.status === 'DECLARED' ? '声明关联' : '暂无法解释')),
    element('p', access.statementId),
    element('p', 'XML 操作标签：' + (access.statementType || '未确定')),
    element('p', access.summary));
  if (access.sqlText != null) block.append(element('p', 'SQL 声明 · 未绑定参数'), element('pre', access.sqlText, 'query-text mapper-sql'));
  const detail = element('details');
  detail.append(element('summary', '查看 Mapper / XML 证据 · ' + (access.evidence || []).length));
  if (access.xmlText != null) detail.append(element('pre', access.xmlText, 'query-text mapper-xml'));
  evidenceLinks(detail, access.evidence);
  (access.diagnostics || []).forEach(code => detail.append(element('p', code)));
  block.append(detail); container.append(block);
}

refreshHistory();
refreshTasks();
if (new URL(location.href).searchParams.has('compareBase')) syncCompareFromUrl();
const initialUrl = new URL(location.href);
if (initialUrl.searchParams.has('task')) watchTask(initialUrl.searchParams.get('task'));
else openSnapshot(initialUrl.searchParams.get('snapshot'));
