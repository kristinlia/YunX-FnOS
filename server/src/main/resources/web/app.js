// 兼容飞牛 nginx 反代前缀（如 /apps/yunx-native/）：接口地址跟着当前页面路径走
const API_BASE = (() => {
  let p = location.pathname || '/';
  const i = p.indexOf('/api/');
  if (i >= 0) p = p.substring(0, i);
  if (p.endsWith('/')) p = p.slice(0, -1);
  else if (/\.[a-z0-9]+$/i.test(p)) p = p.replace(/\/[^\/]*$/, '');
  return p;
})();

const api = async (path, options = {}) => {
  const res = await fetch(API_BASE + path, {
    credentials: 'same-origin',
    headers: { 'Content-Type': 'application/json' },
    ...options,
  });
  if (res.status === 401) {
    showLogin();
    throw new Error('未登录');
  }
  const text = await res.text();
  try { return JSON.parse(text); } catch { return { error: text }; }
};

const $ = (id) => document.getElementById(id);
const fmtSize = (n) => {
  if (!n || n < 0) return '-';
  const u = ['B', 'KB', 'MB', 'GB', 'TB'];
  let v = n, i = 0;
  while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
  return (i >= 2 ? v.toFixed(2) : v.toFixed(0)) + ' ' + u[i];
};
const fmtSpeed = (n) => (n > 0 ? fmtSize(n) + '/s' : '-');

let currentShare = null;
let dirStack = [];

function showLogin() {
  $('login').classList.remove('hidden');
  $('app').classList.add('hidden');
}
function showApp() {
  $('login').classList.add('hidden');
  $('app').classList.remove('hidden');
  loadTasks();
  startTasksPolling();
}

// ---------- 登录 ----------
$('loginBtn').onclick = async () => {
  const msg = $('loginMsg');
  msg.className = 'msg';
  msg.textContent = '登录中…';
  try {
    const r = await api('/api/login', {
      method: 'POST',
      body: JSON.stringify({ username: $('username').value, password: $('password').value }),
    });
    if (r.error) { msg.className = 'msg err'; msg.textContent = r.error; return; }
    showApp();
  } catch (e) {
    msg.className = 'msg err';
    msg.textContent = e.message;
  }
};
$('password').addEventListener('keydown', (e) => { if (e.key === 'Enter') $('loginBtn').click(); });
$('logoutBtn').onclick = async () => { await api('/api/logout', { method: 'POST' }); showLogin(); };

// ---------- 标签切换 ----------
document.querySelectorAll('.tab').forEach((btn) => {
  btn.onclick = () => {
    activeTab = btn.dataset.tab;
    document.querySelectorAll('.tab').forEach((b) => b.classList.toggle('active', b === btn));
    ['resolve', 'tasks', 'accounts', 'settings'].forEach((name) => {
      $('tab-' + name).classList.toggle('hidden', name !== btn.dataset.tab);
    });
    if (btn.dataset.tab === 'tasks') loadTasks();
    if (btn.dataset.tab === 'accounts') loadAccounts();
    if (btn.dataset.tab === 'settings') loadSettings();
  };
});

// ---------- 解析 ----------
$('resolveBtn').onclick = async () => {
  const msg = $('resolveMsg');
  msg.className = 'msg';
  msg.textContent = '解析中，网盘接口较慢时请稍等…';
  const r = await api('/api/resolve', {
    method: 'POST',
    body: JSON.stringify({ link: $('link').value.trim(), pwd: $('pwd').value.trim() }),
  });
  if (r.error) { msg.className = 'msg err'; msg.textContent = r.error; return; }
  msg.textContent = '';
  currentShare = r;
  dirStack = [];
  $('shareTitle').textContent = r.title || '(无标题)';
  $('shareMeta').textContent = r.platformName + ' · ' + (r.files || []).length + ' 项';
  $('fileCard').style.display = '';
  renderFiles(r.files || []);
};

$('p2pBtn').onclick = async () => {
  const msg = $('p2pMsg');
  const url = $('p2pUrl').value.trim();
  if (!url) return;
  msg.className = 'msg';
  msg.textContent = '添加中…';
  const r = await api('/api/add', { method: 'POST', body: JSON.stringify({ url, saveDir: '' }) });
  if (r.error) { msg.className = 'msg err'; msg.textContent = r.error; return; }
  msg.className = 'msg ok';
  msg.textContent = '已添加，去「下载」看进度';
  $('p2pUrl').value = '';
  loadTasks();
};

function renderFiles(files) {
  const box = $('fileList');
  box.innerHTML = '';
  $('backBtn').style.display = dirStack.length ? '' : 'none';
  if (!files.length) { box.innerHTML = '<p class="sub">空目录</p>'; return; }
  files.forEach((f) => {
    const row = document.createElement('div');
    row.className = 'row-item';
    row.innerHTML = `
      <span class="name">${f.isDir ? '📁 ' : '📄 '}${escapeHtml(f.name)}</span>
      <span class="meta">${f.isDir ? '目录' : fmtSize(f.size)}</span>`;
    const btn = document.createElement('button');
    btn.className = 'primary small';
    btn.textContent = f.isDir ? '打开' : '下载';
    btn.onclick = () => (f.isDir ? openDir(f) : downloadFile(f, btn));
    row.appendChild(btn);
    box.appendChild(row);
  });
}

async function openDir(dir) {
  const r = await api('/api/list', {
    method: 'POST',
    body: JSON.stringify({ id: currentShare.id, dirFid: dir.fid }),
  });
  if (r.error) { alert(r.error); return; }
  dirStack.push({ fid: dir.fid, name: dir.name, files: currentShare.files });
  currentShare.files = r.files || [];
  renderFiles(currentShare.files);
}

$('backBtn').onclick = async () => {
  const prev = dirStack.pop();
  if (!prev) return;
  if (dirStack.length === 0) {
    currentShare.files = prev.files || [];
    renderFiles(currentShare.files);
    return;
  }
  const parent = dirStack[dirStack.length - 1];
  const r = await api('/api/list', {
    method: 'POST',
    body: JSON.stringify({ id: currentShare.id, dirFid: parent.fid }),
  });
  currentShare.files = r.files || [];
  renderFiles(currentShare.files);
};

async function downloadFile(file, btn) {
  btn.disabled = true;
  btn.textContent = '取链…';
  const r = await api('/api/download', {
    method: 'POST',
    body: JSON.stringify({ id: currentShare.id, fid: file.fid, saveDir: '' }),
  });
  btn.disabled = false;
  btn.textContent = '下载';
  if (r.error) { alert(r.error); return; }
  btn.textContent = '已加入';
  setTimeout(() => { btn.textContent = '下载'; }, 1500);
  loadTasks();
}

// ---------- 任务（增量渲染 + 自动轮询，进度实时刷新） ----------
let taskEls = new Map(); // id -> { row, meta, bar, err, ops, status }
let tasksTimer = null;
let activeTab = 'resolve';
let tasksLoading = false;

function createTaskRow(t) {
  const row = document.createElement('div');
  row.className = 'row-item';
  row.style.flexDirection = 'column';
  row.style.alignItems = 'stretch';
  const head = document.createElement('div');
  head.className = 'row between';
  const name = document.createElement('span');
  name.className = 'name';
  name.textContent = t.fileName || '(未命名)';
  const meta = document.createElement('span');
  meta.className = 'meta';
  head.appendChild(name); head.appendChild(meta);
  const bar = document.createElement('div');
  bar.className = 'bar';
  const fill = document.createElement('i');
  fill.style.width = '0%';
  bar.appendChild(fill);
  const err = document.createElement('div');
  err.className = 'msg err';
  err.style.display = 'none';
  const ops = document.createElement('div');
  ops.className = 'row';
  ops.style.marginTop = '8px';
  row.appendChild(head); row.appendChild(bar); row.appendChild(err); row.appendChild(ops);
  return { row, meta, fill, err, ops, status: null };
}

function renderTaskOps(el, t) {
  el.ops.innerHTML = '';
  if (t.status === 1 || t.status === 0) el.ops.appendChild(mkBtn('暂停', () => taskOp(t.id, 'pause')));
  if (t.status === 2 || t.status === 3 || t.status === 4) el.ops.appendChild(mkBtn('继续', () => taskOp(t.id, 'resume')));
  el.ops.appendChild(mkBtn('删除', async () => {
    await api('/api/tasks/' + t.id, { method: 'DELETE' });
    loadTasks();
  }));
}

function updateTaskRow(el, t) {
  const pct = t.totalSize > 0 ? Math.min(100, (t.downloadedSize / t.totalSize) * 100) : 0;
  const speed = t.status === 1 ? ' · ' + fmtSpeed(t.speed) : '';
  const pctTxt = t.totalSize > 0 ? ' · ' + pct.toFixed(1) + '%' : '';
  el.meta.textContent = (t.statusText || '') + ' · ' + fmtSize(t.downloadedSize) + ' / ' + fmtSize(t.totalSize) + pctTxt + speed;
  el.fill.style.width = pct.toFixed(2) + '%';
  if (t.errorMsg) { el.err.style.display = ''; el.err.textContent = t.errorMsg; }
  else if (el.err.textContent) { el.err.style.display = 'none'; el.err.textContent = ''; }
  if (el.status !== t.status) { el.status = t.status; renderTaskOps(el, t); }
  else if (!el.ops.childElementCount) renderTaskOps(el, t);
}

async function loadTasks() {
  if (tasksLoading) return;
  tasksLoading = true;
  try {
    const r = await api('/api/tasks');
    if (r.error) return;
    const box = $('taskList');
    const list = (r.tasks || []).slice().reverse();
    if (!list.length) {
      taskEls.forEach((el) => el.row.remove());
      taskEls.clear();
      if (!box.querySelector('p.sub')) box.innerHTML = '<p class="sub">还没有任务</p>';
      return;
    }
    const hint = box.querySelector('p.sub');
    if (hint) hint.remove();
    const seen = new Set();
    list.forEach((t, i) => {
      const key = String(t.id);
      seen.add(key);
      let el = taskEls.get(key);
      if (!el) { el = createTaskRow(t); taskEls.set(key, el); }
      if (box.children[i] !== el.row) box.insertBefore(el.row, box.children[i] || null);
      updateTaskRow(el, t);
    });
    [...taskEls.keys()].forEach((k) => {
      if (!seen.has(k)) { taskEls.get(k).row.remove(); taskEls.delete(k); }
    });
  } finally {
    tasksLoading = false;
  }
}

function startTasksPolling() {
  if (tasksTimer) return;
  tasksTimer = setInterval(() => {
    if (document.hidden || activeTab !== 'tasks') return;
    loadTasks();
  }, 1000);
}

document.addEventListener('visibilitychange', () => {
  if (!document.hidden && activeTab === 'tasks') loadTasks();
});

function mkBtn(text, fn) {
  const b = document.createElement('button');
  b.className = 'ghost small';
  b.textContent = text;
  b.onclick = fn;
  return b;
}

async function taskOp(id, op) {
  await api('/api/tasks/' + id + '/' + op, { method: 'POST' });
  loadTasks();
}

$('refreshTasks').onclick = loadTasks;

// ---------- 账号 ----------
async function loadAccounts() {
  const r = await api('/api/accounts');
  if (r.error) return;
  const box = $('accountList');
  const sel = $('accPlatform');
  box.innerHTML = '';
  sel.innerHTML = '';
  (r.accounts || []).forEach((a) => {
    const row = document.createElement('div');
    row.className = 'row-item';
    row.innerHTML = `<span class="name">${a.name}</span>
      <span class="badge ${a.logged ? 'on' : ''}">${a.logged ? '已登录' : '未登录'}</span>`;
    box.appendChild(row);
    const o = document.createElement('option');
    o.value = a.key;
    o.textContent = a.name;
    sel.appendChild(o);
  });
}

$('addAccBtn').onclick = async () => {
  const msg = $('accMsg');
  msg.className = 'msg';
  const r = await api('/api/accounts', {
    method: 'POST',
    body: JSON.stringify({ platform: $('accPlatform').value, credential: $('accCredential').value.trim() }),
  });
  if (r.error) { msg.className = 'msg err'; msg.textContent = r.error; return; }
  msg.className = 'msg ok';
  msg.textContent = '已保存';
  $('accCredential').value = '';
  loadAccounts();
};

// ---------- 设置 ----------
async function loadSettings() {
  const r = await api('/api/settings');
  if (r.error) return;
  $('downloadDir').value = r.downloadDir || '';
  $('dirHint').textContent = '默认目录：' + (r.defaultDownloadDir || '') +
    (r.downloadDirWritable ? '' : '（当前目录不可写，请检查权限）');
}

$('saveSettings').onclick = async () => {
  const msg = $('settingsMsg');
  msg.className = 'msg';
  msg.textContent = '保存中…';
  const r = await api('/api/settings', {
    method: 'POST',
    body: JSON.stringify({ downloadDir: $('downloadDir').value.trim() }),
  });
  if (r.error) { msg.className = 'msg err'; msg.textContent = r.error; return; }
  msg.className = 'msg ok';
  msg.textContent = '已保存：' + (r.downloadDir || '') + '（新任务写入这里，进行中的任务不变）';
  loadSettings();
};

$('resetDir').onclick = async () => {
  const msg = $('settingsMsg');
  const r = await api('/api/settings', {
    method: 'POST',
    body: JSON.stringify({ resetDownloadDir: true }),
  });
  if (r.error) { msg.className = 'msg err'; msg.textContent = r.error; return; }
  msg.className = 'msg ok';
  msg.textContent = '已恢复默认目录：' + (r.downloadDir || '');
  loadSettings();
};

$('savePassword').onclick = async () => {
  const msg = $('passwordMsg');
  msg.className = 'msg';
  const oldPwd = $('oldPassword').value;
  const newPwd = $('newPassword').value;
  if (newPwd !== $('newPassword2').value) {
    msg.className = 'msg err';
    msg.textContent = '两次输入的新密码不一致';
    return;
  }
  const r = await api('/api/password', {
    method: 'POST',
    body: JSON.stringify({ oldPassword: oldPwd, newPassword: newPwd }),
  });
  if (r.error) { msg.className = 'msg err'; msg.textContent = r.error; return; }
  $('oldPassword').value = ''; $('newPassword').value = ''; $('newPassword2').value = '';
  msg.className = 'msg ok';
  msg.textContent = '密码已修改，请用新密码重新登录';
  setTimeout(showLogin, 1200);
};

function escapeHtml(s) {
  return String(s == null ? '' : s).replace(/[&<>"']/g, (c) => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
  }[c]));
}

// 启动：先探测登录态
(async () => {
  const r = await api('/api/info');
  if (r && !r.error) showApp(); else showLogin();
})();
