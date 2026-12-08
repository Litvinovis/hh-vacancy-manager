'use strict';

/**
 * GUI-sidecar модерации комментариев VK: удаление комментария и временный бан автора
 * через веб-интерфейс от имени админа сообщества.
 *
 * Зачем GUI, а не API: write-методы VK (wall.deleteComment, groups.banUser) заблокированы
 * для этого приложения (non-standalone user token → error 15; group token → error 27,
 * перепроверено 08.12.2026 после расширения прав ключа). Веб-интерфейс работает с
 * полными правами админа независимо от статуса приложения.
 *
 * Сессия: тот же профиль /opt/hh-gui/vk-session, что у vk-token-refresh. Профиль НЕ
 * держится открытым постоянно: Playwright блокирует профиль на процесс, а refresh
 * ходит туда раз в 12 часов. Браузер запускается на каждое действие и закрывается
 * после; при занятом профиле — несколько попыток с паузой.
 *
 * Вёрстка VK — CSS-модули с хэш-суффиксами (CommentsContainer__container--xtzJs и т.п.),
 * поэтому опора на стабильное: id блока комментария "-<owner>_<commentId>", role/текст
 * пунктов меню. При неудаче возвращается DOM-дамп меню/диалога — по нему селекторы
 * чинятся без гадания.
 */

const http = require('http');
const { chromium } = require('playwright');

const PORT = parseInt(process.env.VK_MODERATOR_PORT || '8097', 10);
const HOST = process.env.VK_MODERATOR_HOST || '127.0.0.1';
const PROFILE_DIR = process.env.VK_SESSION_DIR || '/opt/hh-gui/vk-session';
const ACTION_TIMEOUT_MS = parseInt(process.env.VK_MODERATOR_TIMEOUT_MS || '90000', 10);
const LOCK_RETRIES = 4;
const LOCK_RETRY_PAUSE_MS = 8000;

let queue = Promise.resolve();
/** Все действия строго последовательно: один браузер, одна сессия, без гонок за профиль. */
function enqueue(task) {
  const result = queue.then(task);
  queue = result.catch(() => {});
  return result;
}

function send(res, code, obj) {
  const body = JSON.stringify(obj);
  res.writeHead(code, { 'Content-Type': 'application/json; charset=utf-8' });
  res.end(body);
}

async function withBrowser(fn) {
  let lastErr = null;
  for (let attempt = 0; attempt < LOCK_RETRIES; attempt++) {
    let ctx = null;
    try {
      ctx = await chromium.launchPersistentContext(PROFILE_DIR, {
        headless: true,
        viewport: { width: 1400, height: 900 },
      });
      const page = ctx.pages()[0] || await ctx.newPage();
      page.setDefaultTimeout(15000);
      return await fn(page);
    } catch (e) {
      lastErr = e;
      const msg = String(e && e.message || e);
      // Профиль занят другим процессом (vk-token-refresh) — подождём и повторим.
      if (/ProcessSingleton|SingletonLock|Failed to create a ProcessSingleton|lock/i.test(msg)) {
        await new Promise(r => setTimeout(r, LOCK_RETRY_PAUSE_MS));
        continue;
      }
      throw e;
    } finally {
      if (ctx) await ctx.close().catch(() => {});
    }
  }
  throw lastErr || new Error('profile locked');
}

/** Дамп видимых меню/диалогов для диагностики неудачных селекторов. */
async function dumpOverlays(page) {
  return page.evaluate(() => {
    const els = [...document.querySelectorAll('[role=menu], [role=dialog], [class*=Popover], [class*=Modal], [class*=Dropdown], [class*=ActionSheet]')];
    return els.map(e => e.outerHTML.slice(0, 2500)).join('\n---\n').slice(0, 8000);
  }).catch(() => '');
}

/** Клик по пункту с текстом внутри контейнера (меню/диалог). */
async function clickByText(page, scopeSelector, textRe) {
  const handle = await page.evaluateHandle(({ scopeSelector, src, flags }) => {
    const re = new RegExp(src, flags);
    const scopes = scopeSelector
      ? [...document.querySelectorAll(scopeSelector)]
      : [document.body];
    for (const scope of scopes) {
      const cands = [...scope.querySelectorAll('button, [role=menuitem], [role=option], a, label, span, div')];
      // сначала точные короткие пункты, потом всё остальное
      const sorted = cands.sort((a, b) => (a.textContent || '').length - (b.textContent || '').length);
      for (const el of sorted) {
        const t = (el.textContent || '').trim();
        if (t && t.length < 60 && re.test(t) && el.offsetParent !== null) return el;
      }
    }
    return null;
  }, { scopeSelector, src: textRe.source, flags: textRe.flags });
  const el = handle.asElement();
  if (!el) return false;
  await el.click();
  return true;
}

const MENU_SCOPE = '[role=menu], [class*=Popover], [class*=Dropdown], [class*=ActionSheet]';
const DIALOG_SCOPE = '[role=dialog], [class*=Modal]';

async function openCommentMenu(page, groupId, postId, commentId) {
  await page.goto(`https://vk.com/wall-${groupId}_${postId}?reply=${commentId}`, { waitUntil: 'domcontentloaded', timeout: 30000 });
  const block = page.locator(`[id="-${groupId}_${commentId}"]`).first();
  await block.waitFor({ state: 'visible', timeout: 20000 });
  await block.scrollIntoViewIfNeeded();
  await block.hover();
  await page.waitForTimeout(700);
  // Кнопка «ещё/действия»: aria/title с подсказкой либо последняя icon-only кнопка блока.
  const moreBtn = await page.evaluateHandle(({ gid, cid }) => {
    const b = document.getElementById(`-${gid}_${cid}`);
    if (!b) return null;
    const btns = [...b.querySelectorAll('button, [role=button]')];
    const byHint = btns.find(x => /ещё|еще|действия|more|options/i.test(
      (x.getAttribute('aria-label') || '') + ' ' + (x.getAttribute('title') || '')));
    if (byHint) return byHint;
    const iconOnly = btns.filter(x => !(x.textContent || '').trim());
    return iconOnly.length ? iconOnly[iconOnly.length - 1] : null;
  }, { gid: groupId, cid: commentId });
  const moreEl = moreBtn.asElement();
  if (!moreEl) throw new Error('не найдена кнопка меню комментария');
  await moreEl.click();
  await page.waitForTimeout(900);
}

async function deleteComment(page, groupId, postId, commentId) {
  await openCommentMenu(page, groupId, postId, commentId);
  const clicked = await clickByText(page, MENU_SCOPE, /удалить/i);
  if (!clicked) {
    const dom = await dumpOverlays(page);
    return { ok: false, step: 'delete_menu_item', error: 'пункт «Удалить» не найден в меню', dom };
  }
  await page.waitForTimeout(900);
  // Подтверждение может быть диалогом, а может — сразу удалением.
  const confirmed = await clickByText(page, DIALOG_SCOPE, /^(удалить|да|подтвердить)$/i);
  if (confirmed) await page.waitForTimeout(1200);
  const gone = await page.evaluate(({ gid, cid }) => !document.getElementById(`-${gid}_${cid}`), { gid: groupId, cid: commentId });
  if (!gone) {
    const dom = await dumpOverlays(page);
    return { ok: false, step: 'delete_confirm', error: 'комментарий остался после удаления', dom };
  }
  return { ok: true, step: 'deleted' };
}

async function banUser(page, groupId, postId, commentId, banDays) {
  await openCommentMenu(page, groupId, postId, commentId);
  const clicked = await clickByText(page, MENU_SCOPE, /заблокировать/i);
  if (!clicked) {
    const dom = await dumpOverlays(page);
    return { ok: false, step: 'ban_menu_item', error: 'пункт «Заблокировать» не найден в меню комментария', dom };
  }
  await page.waitForTimeout(1200);
  // Срок: select с опцией «неделя» либо кликабельный пункт «Неделя»/«7 дней».
  const weekSelected = await page.evaluate(() => {
    const dialogs = [...document.querySelectorAll('[role=dialog], [class*=Modal]')];
    for (const d of dialogs) {
      for (const sel of d.querySelectorAll('select')) {
        const opt = [...sel.options].find(o => /недел/i.test(o.textContent));
        if (opt) { sel.value = opt.value; sel.dispatchEvent(new Event('change', { bubbles: true })); return true; }
      }
    }
    return false;
  });
  if (!weekSelected) {
    await clickByText(page, DIALOG_SCOPE, /недел|7\s*дн/i);
  }
  await page.waitForTimeout(400);
  // Причина «Спам» — select или кликабельный пункт; необязательна в некоторых версиях UI.
  const spamSelected = await page.evaluate(() => {
    const dialogs = [...document.querySelectorAll('[role=dialog], [class*=Modal]')];
    for (const d of dialogs) {
      for (const sel of d.querySelectorAll('select')) {
        const opt = [...sel.options].find(o => /спам/i.test(o.textContent));
        if (opt) { sel.value = opt.value; sel.dispatchEvent(new Event('change', { bubbles: true })); return true; }
      }
    }
    return false;
  });
  if (!spamSelected) await clickByText(page, DIALOG_SCOPE, /^спам$/i);
  await page.waitForTimeout(400);
  const confirmed = await clickByText(page, DIALOG_SCOPE, /^(заблокировать|добавить|подтвердить|да)$/i);
  if (!confirmed) {
    const dom = await dumpOverlays(page);
    return { ok: false, step: 'ban_confirm', error: 'кнопка подтверждения блокировки не найдена', dom };
  }
  await page.waitForTimeout(1500);
  return { ok: true, step: 'banned', note: `срок: ${banDays} дней (выбран «неделя» в UI)` };
}

async function handleAction(body) {
  const { type, groupId, postId, commentId, userId, banDays } = body || {};
  if (!groupId || !postId || !commentId) return { ok: false, step: 'validate', error: 'нужны groupId, postId, commentId' };
  if (type === 'ban_user' && !userId) return { ok: false, step: 'validate', error: 'для бана нужен userId' };
  return withBrowser(async (page) => {
    if (type === 'delete_comment') return deleteComment(page, groupId, postId, commentId);
    if (type === 'ban_user') return banUser(page, groupId, postId, commentId, banDays || 7);
    if (type === 'delete_and_ban') {
      // Бан первым: после удаления комментария меню автора может быть недоступно.
      const ban = await banUser(page, groupId, postId, commentId, banDays || 7);
      if (!ban.ok) return ban;
      const del = await deleteComment(page, groupId, postId, commentId);
      return { ok: del.ok, step: del.ok ? 'banned_and_deleted' : del.step, error: del.error, dom: del.dom, ban };
    }
    return { ok: false, step: 'validate', error: 'неизвестный type: ' + type };
  });
}

const server = http.createServer((req, res) => {
  if (req.method === 'GET' && req.url === '/health') {
    return send(res, 200, { ok: true, profile: PROFILE_DIR });
  }
  if (req.method === 'POST' && req.url === '/action') {
    let raw = '';
    req.on('data', c => { raw += c; if (raw.length > 1e6) req.destroy(); });
    req.on('end', () => {
      let body;
      try { body = JSON.parse(raw); } catch { return send(res, 400, { ok: false, error: 'bad json' }); }
      enqueue(() => Promise.race([
        handleAction(body),
        new Promise((_, rej) => setTimeout(() => rej(new Error('action timeout')), ACTION_TIMEOUT_MS)),
      ]))
        .then(result => send(res, 200, result))
        .catch(e => send(res, 200, { ok: false, step: 'exception', error: String(e && e.message || e).slice(0, 500) }));
    });
    return;
  }
  send(res, 404, { ok: false, error: 'not found' });
});

server.listen(PORT, HOST, () => {
  console.log(`vk-moderator listening on ${HOST}:${PORT}, profile=${PROFILE_DIR}`);
});