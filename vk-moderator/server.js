'use strict';

/**
 * GUI-sidecar модерации комментариев VK: удаление комментария и временный бан автора
 * через веб-интерфейс от имени админа сообщества.
 *
 * Зачем GUI, а не API: VK write-методы (wall.deleteComment, groups.banUser) для этого
 * приложения заблокированы (non-standalone user token → error 15; group token → error 27,
 * перепроверено 08.12.2026 после расширения прав ключа). Веб-интерфейс работает с
 * полными правами админа независимо от статуса приложения.
 *
 * Сессия: тот же профиль /opt/hh-gui/vk-session, что у vk-token-refresh. Профиль НЕ
 * держится открытым постоянно: Playwright блокирует профиль на процесс, а refresh
 * ходит туда раз в 12 часов. Браузер запускается на каждое действие и закрывается
 * после; при занятом профиле — несколько попыток с паузой.
 *
 * Вёрстка VK — CSS-модули с хэш-суффиксами, поэтому опора на стабильное. Живой замер
 * 15.12.2026 на реальном спаме (комментарий 3011 поста 2526) показал:
 * - id блока комментария — «<id автора>_<id комментария>», а НЕ «-<id группы>_<cid>»:
 *   для юзерских комментариев это положительный id автора (именно им первый бой
 *   и падал — waitFor 20 с на несуществующий селектор, находки 1–2);
 * - действия «Пожаловаться»/«Удалить» — inline-кнопки блока, никакого меню «ещё» нет;
 * - «Удалить» срабатывает мгновенно, окна подтверждения у этого вида нет;
 * - диалог «Пожаловаться» наполняется асинхронно: сразу после клика в DOM только
 *   скорлупа с кнопкой «Закрыть», содержимое появляется позже.
 * Бан идёт через этот диалог (у группы прав на write-API нет, а в репорте админа
 * сообщества есть блокировка в сообществе). Если VK поменяет вёрстку — действия
 * валятся на первом не найденном контроле и уносят в ответ DOM-дамп, им же и
 * починяются (см. VkCommentModerationService.executeAction: dom пишется в аудит).
 */

const http = require('http');
const { chromium } = require('playwright');

const PORT = parseInt(process.env.VK_MODERATOR_PORT || '8097', 10);
const HOST = process.env.VK_MODERATOR_HOST || '127.0.0.1';
const PROFILE_DIR = process.env.VK_SESSION_DIR || '/opt/hh-gui/vk-session';
// delete_and_ban = два открывания страницы + диалог + проверки; в 90 с Worst-case не
// влезал бы, в 120 влезает с запасом (боевой клиент ждёт ответа 150 с).
const ACTION_TIMEOUT_MS = parseInt(process.env.VK_MODERATOR_TIMEOUT_MS || '120000', 10);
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

/** HTML блока комментария — при сбое inline-кнопки меню/диалога в дампе нет, а блок есть. */
async function blockHtml(page, sel) {
  return page.evaluate((s) => {
    const b = document.querySelector(s);
    return b ? b.outerHTML.slice(0, 6000) : '(блок не найден в DOM)';
  }, sel).catch(() => '');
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

/**
 * Открывает пост с анкором на комментарий и дожимает блок до видимого.
 * authorId — из комментария (положительный id юзера; у групповых — отрицательный),
 * в DOM это буквально id блока. Повтор через свежий goto: VK иногда отдаёт страницу,
 * где тред под анкором ещё не развёрнут. true — блок на экране; false — комментария
 * на стене нет (уже удалён автором/фильтром VK — случай находки 2 от 14.12.2026).
 */
async function ensureCommentVisible(page, authorId, groupId, postId, commentId) {
  const sel = `[id="${authorId}_${commentId}"]`;
  for (let round = 0; round < 2; round++) {
    await page.goto(`https://vk.com/wall-${groupId}_${postId}?reply=${commentId}`,
      { waitUntil: 'domcontentloaded', timeout: 30000 });
    try {
      await page.waitForSelector(sel, { state: 'visible', timeout: 15000 });
      await page.evaluate((s) => document.querySelector(s)?.scrollIntoView({ block: 'center' }), sel).catch(() => {});
      return true;
    } catch {
      // нет блока — одна пересадка на свежую загрузку, потом считаем его отсутствующим
    }
  }
  return false;
}

/** Клик по inline-кнопке блока комментария (в замеренном виде это «Удалить»/«Пожаловаться»). */
async function clickBlockButton(page, sel, textRe) {
  return page.evaluate(({ s, src }) => {
    const b = document.querySelector(s);
    if (!b) return false;
    const re = new RegExp(src, 'i');
    const btn = [...b.querySelectorAll('button,[role=button]')].find(x => re.test((x.textContent || '').trim()));
    if (!btn) return false;
    btn.click();
    return true;
  }, { s: sel, src: textRe.source });
}

/**
 * Ждёт не скорлупу диалога, а его содержимое: сразу после клика «Пожаловаться» в DOM
 * только кнопка «Закрыть», причины подгружаются (замер 15.12.2026).
 */
async function waitDialogContent(page, textRe, timeoutMs = 8000) {
  const t0 = Date.now();
  while (Date.now() - t0 < timeoutMs) {
    const ready = await page.evaluate(({ scope, src }) => {
      const re = new RegExp(src, 'i');
      return [...document.querySelectorAll(scope)].some(d => d.offsetParent !== null && re.test(d.innerText || ''));
    }, { scope: DIALOG_SCOPE, src: textRe.source }).catch(() => false);
    if (ready) return true;
    await page.waitForTimeout(500);
  }
  return false;
}

async function deleteComment(page, authorId, groupId, postId, commentId) {
  const sel = `[id="${authorId}_${commentId}"]`;
  if (!await ensureCommentVisible(page, authorId, groupId, postId, commentId)) {
    return { ok: true, step: 'already_deleted' };
  }
  if (!await clickBlockButton(page, sel, /удалить/i)) {
    return { ok: false, step: 'delete_button', error: 'inline-кнопка «Удалить» не найдена в блоке комментария', dom: await blockHtml(page, sel) };
  }
  await page.waitForTimeout(1000);
  // В замеренном виде подтверждения нет и блок исчезает сразу; если VK вернёт диалог
  // подтверждения в другом layout — жмём и его (без диалога клик молча ничего не делает).
  await clickByText(page, DIALOG_SCOPE, /^(удалить|да|подтвердить)$/i).catch(() => false);
  const gone = await page.waitForFunction((s) => !document.querySelector(s), sel, { timeout: 10000 })
    .then(() => true).catch(() => false);
  if (!gone) {
    return { ok: false, step: 'delete_verify', error: 'комментарий остался на стене после удаления', dom: await dumpOverlays(page) };
  }
  return { ok: true, step: 'deleted' };
}

/**
 * Бан в сообщество через диалог «Пожаловаться»: причина, тумблер блокировки, срок,
 * подтверждение. Каждый контроль ищется строго внутри видимого диалога; на первом
 * ненайденном — выход БЕЗ кликов дальше и с DOM-дампом, чтобы недокалиброванный
 * селектор не превратился в случайную жалобу VK вместо бана.
 */
async function banUser(page, authorId, groupId, postId, commentId, banDays) {
  const sel = `[id="${authorId}_${commentId}"]`;
  if (!await ensureCommentVisible(page, authorId, groupId, postId, commentId)) {
    return { ok: false, step: 'ban_comment_absent', error: 'комментария нет на стене — бан через репорт недоступен, нужен другой путь (id автора: ' + authorId + ')' };
  }
  if (!await clickBlockButton(page, sel, /пожаловаться/i)) {
    return { ok: false, step: 'ban_report_button', error: 'inline-кнопка «Пожаловаться» не найдена в блоке', dom: await blockHtml(page, sel) };
  }
  if (!await waitDialogContent(page, /спам|причин|осторж|заблокир/i)) {
    return { ok: false, step: 'ban_dialog_empty', error: 'диалог «Пожаловаться» не наполнился за 8 с', dom: await dumpOverlays(page) };
  }
  // Причина «Спам» — как в изначальном сценарии (бан «без отчисления подписчиков» за спам).
  if (!await clickByText(page, DIALOG_SCOPE, /спам/i)) {
    return { ok: false, step: 'ban_reason', error: 'причина «Спам» не найдена в диалоге', dom: await dumpOverlays(page) };
  }
  await page.waitForTimeout(400);
  // Тумблер блокировки в сообществе: без него диалог — просто жалоба в VK, а не бан.
  const toggled = await page.evaluate(() => {
    for (const d of document.querySelectorAll('[role=dialog], [class*=Modal]')) {
      if (d.offsetParent === null) continue;
      for (const c of d.querySelectorAll('[role=checkbox], [role=switch], input[type=checkbox], label')) {
        const t = (((c.textContent || '') + ' ' + (c.getAttribute('aria-label') || '')).toLowerCase());
        if (/заблокир|чёрн|черн/.test(t)) { c.click(); return true; }
      }
    }
    return false;
  });
  if (!toggled) {
    return { ok: false, step: 'ban_toggle', error: 'в диалоге нет переключателя блокировки (только жалоба VK?)', dom: await dumpOverlays(page) };
  }
  // Срок «Неделя»: select либо кликабельный пункт (дефолт мог быть «навсегда» — не подходит).
  const weekSelected = await page.evaluate(() => {
    for (const d of document.querySelectorAll('[role=dialog], [class*=Modal]')) {
      if (d.offsetParent === null) continue;
      for (const sel2 of d.querySelectorAll('select')) {
        const opt = [...sel2.options].find(o => /недел/i.test(o.textContent));
        if (opt) { sel2.value = opt.value; sel2.dispatchEvent(new Event('change', { bubbles: true })); return true; }
      }
    }
    return false;
  });
  if (!weekSelected) await clickByText(page, DIALOG_SCOPE, /недел|7\s*дн/i);
  await page.waitForTimeout(400);
  // Подтверждение — последняя подходящая кнопка диалога (футер ниже скорлупы, X-«Закрыть» — первая).
  const submitted = await page.evaluate(() => {
    const re = /^(заблокировать|добавить в чёрный список|пожаловаться|отправить|подтвердить)$/i;
    let hit = null;
    for (const d of document.querySelectorAll('[role=dialog], [class*=Modal]')) {
      if (d.offsetParent === null) continue;
      for (const b of d.querySelectorAll('button, [role=button]')) {
        if (b.offsetParent !== null && re.test((b.textContent || '').trim())) hit = b;
      }
    }
    if (!hit) return false;
    hit.click();
    return true;
  });
  if (!submitted) {
    return { ok: false, step: 'ban_submit', error: 'кнопка подтверждения блокировки не найдена', dom: await dumpOverlays(page) };
  }
  await page.waitForTimeout(1500);
  const closed = await page.evaluate(() =>
    ![...document.querySelectorAll('[role=dialog], [class*=Modal]')].some(d => d.offsetParent !== null));
  if (!closed) {
    return { ok: false, step: 'ban_result', error: 'диалог не закрылся после подтверждения', dom: await dumpOverlays(page) };
  }
  return { ok: true, step: 'banned', note: `срок: ${banDays} дней (выбрана «неделя» в UI)` };
}

async function handleAction(body) {
  const { type, groupId, postId, commentId, userId, banDays } = body || {};
  if (!groupId || !postId || !commentId) return { ok: false, step: 'validate', error: 'нужны groupId, postId, commentId' };
  if (type === 'ban_user' && !userId) return { ok: false, step: 'validate', error: 'для бана нужен userId' };
  // userId в контракте — автор комментария (VkModeratorClient шлёт finding.authorId);
  // именно он образует id блока в DOM (замер 15.12.2026), а не id группы.
  if (!userId) return { ok: false, step: 'validate', error: 'нужен userId (автор комментария)' };
  return withBrowser(async (page) => {
    if (type === 'delete_comment') return deleteComment(page, userId, groupId, postId, commentId);
    if (type === 'ban_user') return banUser(page, userId, groupId, postId, commentId, banDays || 7);
    if (type === 'delete_and_ban') {
      // Бан первым: его контролы живут в репорте под комментарием, после удаления они
      // недоступны. Но результат бана не должен удерживать удаление — спам обязан
      // уйти со стены даже до калибровки бан-селекторов; итоговый ok = судьба удаления.
      const ban = await banUser(page, userId, groupId, postId, commentId, banDays || 7)
        .catch(e => ({ ok: false, step: 'ban_exception', error: String(e && e.message || e).slice(0, 300) }));
      const del = await deleteComment(page, userId, groupId, postId, commentId);
      return {
        ok: del.ok && ban.ok,
        step: del.ok ? (ban.ok ? 'banned_and_deleted' : 'deleted_ban_incomplete') : del.step,
        error: del.ok ? (ban.ok ? undefined : ban.error) : del.error,
        dom: del.ok ? (ban.ok ? undefined : ban.dom) : del.dom,
        ban,
      };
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
