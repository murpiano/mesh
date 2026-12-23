'use strict';

// The desktop preview simulates the Windows UI from src/windows/Mesh.App. Everything here is
// local to the browser: there is no network session, no filesystem access and no clipboard
// request to another device. The structure follows MainWindow.xaml and its code-behind so the
// preview keeps the same wording and states as the app.

const STR = {
  en: {
    caption: 'Desktop preview',
    note: 'Interactive preview — click a device to open it, then try chat, shared folders, casting and settings.',
    note2: 'The demo is simulated. Device features require the installed Mesh apps.',

    devices: 'Devices', status: 'Status', name: 'Name', state: 'State',
    stateAria: 'Change connection state', castAvailable: 'Casting available',
    connected: 'Connected', connecting: 'Connecting', trusted: 'Trusted', available: 'Available',
    conn_connected: 'connected', conn_connecting: 'connecting', conn_disconnect: 'disconnect',
    conn_available: 'available', conn_unpaired: 'unpaired', conn_offline: 'offline',

    chat: 'chat', shared: 'shared', cast: 'cast',
    settings: 'Settings', deviceName: 'Device name', save: 'Save', saved: 'Saved ✓',
    language: 'Language', theme: 'Theme', dark: 'Dark', light: 'Light', system: 'System',
    startup: 'Launch at startup', blacklist: 'Blacklist', close: 'Close', remove: 'Remove',
    noBlocked: 'No blocked devices.', nameSaved: 'Device name saved.',
    nameInvalid: 'Enter a device name up to 64 characters.',

    share: 'Share', modified: 'Modified', folderEmpty: 'Folder is empty.',
    fileHint: 'Double-click to open; right-click for actions',
    fileMenuAria: n => `Actions for ${n}`,

    noMessages: 'No messages yet — say hi.', messagePlaceholder: 'Type a message…', messageAria: 'Message',
    send: 'Send', getClipboard: 'Get clipboard', gettingClipboard: 'Getting clipboard...',
    clipboardReceived: 'Clipboard received.', connectToDeviceFirst: 'Connect to this device first.',
    notConnectedHint: 'Not connected — connect on the Devices tab to send.',

    copy: 'Copy', edit: 'Edit', delete: 'Delete', rename: 'Rename',
    editMessage: 'Edit message', deleteMessage: 'Delete message', deleteMessageQuestion: 'Delete this message?',
    copied: 'Copied.', copyFailed: 'Clipboard is busy, try again.',
    invalidFileName: 'Enter a valid file name.', fileExists: 'A file with this name already exists.',
    openUnavailable: 'Opening files is only available in the installed app.', sharedDialog: 'Shared',
    deleteFileTitle: n => `Delete ${n}?`, deleteFileMessage: 'This cannot be undone.',
    ok: 'OK', cancel: 'Cancel',

    castSound: 'Cast sound', screenToShare: 'Screen to share', qualityAria: 'Cast quality',
    castTechAria: 'Cast technology', monitorAria: 'Screen to share',
    castThisScreen: 'Cast this screen', stopCasting: 'Stop casting',
    thisCanBeShown: n => `This PC's screen can be shown on ${n}.`,
    thisIsSent: n => `This PC's screen is being sent to ${n}.`,
    waitingFor: n => `Waiting for ${n} to receive the screen...`,
    sharingScreen: "Sharing this PC's screen.", castStopped: 'Cast stopped.',
    unsupportedGoogle: 'This device does not support Google Cast.',
    unsupportedMiracast: 'This device does not support Miracast.',
    connectToCast: n => `Connect to ${n} to cast your screen.`,
    quality: q => `Quality ${q} — smooth to sharp`,
    m1: 'Display 1 (1920 × 1080) · Primary', m2: 'Display 2 (2560 × 1440)', mAll: 'All displays on one screen',

    connectingTo: n => `Connecting to ${n}...`, enterCode: 'Enter code', codeFrom: n => `Code from ${n}`,
    submit: 'Submit', previewCodeHint: 'Preview tip: any six digits will do.',
    enterSixDigits: 'Enter the six-digit code.', pairedWith: n => `Paired with ${n}.`,
    connectedTrusted: n => `Connected to ${n} (trusted).`, cannotReach: n => `Could not reach ${n}.`,

    unpair: 'Unpair', removePairing: n => `Remove pairing with ${n}?`, block: 'Block',
    blockQuestion: n => `Block ${n}? It leaves the device list and its connections are refused.`,
    blockedToast: n => `Blocked ${n}.`, unblockedToast: n => `${n} was removed from the blacklist.`,
    unpairedToast: n => `Unpaired ${n}.`,
    sharingOn: n => `Sharing with ${n}.`, sharingOff: n => `Stopped sharing with ${n}.`,
    noDevices: 'No devices found.'
  },
  ru: {
    caption: 'Предпросмотр приложения',
    note: 'Интерактивный предпросмотр — откройте устройство и попробуйте чат, общую папку, трансляцию и настройки.',
    note2: 'Демо имитирует интерфейс. Для работы функций установите приложения Mesh.',

    devices: 'Устройства', status: 'Статус', name: 'Имя', state: 'Состояние',
    stateAria: 'Изменить состояние подключения', castAvailable: 'Доступна трансляция',
    connected: 'Подключено', connecting: 'Подключение', trusted: 'Сопряжено', available: 'Доступно',
    conn_connected: 'подключено', conn_connecting: 'подключение', conn_disconnect: 'отключено',
    conn_available: 'доступно', conn_unpaired: 'не сопряжено', conn_offline: 'не в сети',

    chat: 'чат', shared: 'общая папка', cast: 'трансляция',
    settings: 'Настройки', deviceName: 'Имя устройства', save: 'Сохранить', saved: 'Сохранено ✓',
    language: 'Язык', theme: 'Тема', dark: 'Тёмная', light: 'Светлая', system: 'Система',
    startup: 'Запускать вместе с Windows', blacklist: 'Чёрный список', close: 'Закрыть', remove: 'Убрать',
    noBlocked: 'Нет заблокированных устройств.', nameSaved: 'Имя устройства сохранено.',
    nameInvalid: 'Введите имя устройства длиной до 64 символов.',

    share: 'Расшарить', modified: 'Дата изменения', folderEmpty: 'Папка пуста.',
    fileHint: 'Двойной щелчок — открыть, правый — действия',
    fileMenuAria: n => `Действия для ${n}`,

    noMessages: 'Сообщений пока нет — напишите первым.', messagePlaceholder: 'Введите сообщение…', messageAria: 'Сообщение',
    send: 'Отправить', getClipboard: 'Получить буфер', gettingClipboard: 'Получаем буфер…',
    clipboardReceived: 'Буфер обмена получен.', connectToDeviceFirst: 'Сначала подключитесь к этому устройству.',
    notConnectedHint: 'Нет подключения — подключитесь на вкладке «Устройства», чтобы отправлять сообщения.',

    copy: 'Копировать', edit: 'Изменить', delete: 'Удалить', rename: 'Переименовать',
    editMessage: 'Изменить сообщение', deleteMessage: 'Удалить сообщение', deleteMessageQuestion: 'Удалить это сообщение?',
    copied: 'Скопировано.', copyFailed: 'Буфер обмена занят, попробуйте ещё раз.',
    invalidFileName: 'Введите корректное имя файла.', fileExists: 'Файл с таким именем уже существует.',
    openUnavailable: 'Открывать файлы можно только в установленном приложении.', sharedDialog: 'Общая папка',
    deleteFileTitle: n => `Удалить ${n}?`, deleteFileMessage: 'Это действие нельзя отменить.',
    ok: 'ОК', cancel: 'Отмена',

    castSound: 'Транслировать звук', screenToShare: 'Экран для показа', qualityAria: 'Качество трансляции',
    castTechAria: 'Технология трансляции', monitorAria: 'Экран для показа',
    castThisScreen: 'Транслировать этот экран', stopCasting: 'Остановить трансляцию',
    thisCanBeShown: n => `Экран этого ПК можно показать на ${n}.`,
    thisIsSent: n => `Экран этого ПК транслируется на ${n}.`,
    waitingFor: n => `Ждём, пока ${n} примет экран…`,
    sharingScreen: 'Экран этого ПК транслируется.', castStopped: 'Трансляция остановлена.',
    unsupportedGoogle: 'Это устройство не поддерживает Google Cast.',
    unsupportedMiracast: 'Это устройство не поддерживает Miracast.',
    connectToCast: n => `Подключитесь к ${n}, чтобы транслировать экран.`,
    quality: q => `Качество ${q} — от плавного к чёткому`,
    m1: 'Экран 1 (1920 × 1080) · основной', m2: 'Экран 2 (2560 × 1440)', mAll: 'Все экраны на одном устройстве',

    connectingTo: n => `Подключение к ${n}...`, enterCode: 'Введите код', codeFrom: n => `Код от ${n}`,
    submit: 'Отправить', previewCodeHint: 'Подсказка: в демо подойдут любые шесть цифр.',
    enterSixDigits: 'Введите шестизначный код.', pairedWith: n => `Сопряжено с ${n}.`,
    connectedTrusted: n => `Подключено к ${n} (доверенное устройство).`, cannotReach: n => `Не удалось связаться с ${n}.`,

    unpair: 'Разорвать пару', removePairing: n => `Удалить сопряжение с ${n}?`, block: 'Заблокировать',
    blockQuestion: n => `Заблокировать ${n}? Устройство исчезнет из списка, а его подключения будут отклоняться.`,
    blockedToast: n => `Устройство ${n} заблокировано.`, unblockedToast: n => `Устройство ${n} удалено из чёрного списка.`,
    unpairedToast: n => `Сопряжение с ${n} удалено.`,
    sharingOn: n => `Общий доступ для ${n} включён.`, sharingOff: n => `Общий доступ для ${n} выключен.`,
    noDevices: 'Устройства не найдены.'
  }
};

const POSITIVE_LABELS = new Set(['Connect', 'Yes', 'OK', 'Save', 'Allow', 'Re-pair', 'Submit',
  'Подключить', 'Да', 'ОК', 'Сохранить', 'Разрешить', 'Сопрячь заново', 'Отправить']);
const NEGATIVE_LABELS = new Set(['Disconnect', 'Unpair', 'Delete', 'Cancel', 'No', 'Deny', 'Block',
  'Отключить', 'Разорвать пару', 'Удалить', 'Отмена', 'Нет', 'Запретить', 'Заблокировать']);

let nextMsgId = 1;
function msg(own, text) { return { id: nextMsgId++, own, text }; }
function newFiles() {
  return [
    { id: 'f1', name: 'Photos', dir: true, modified: '18.12.2026 14:22' },
    { id: 'f2', name: 'Trip-2026', dir: true, modified: '17.12.2026 09:10' },
    { id: 'f3', name: 'notes.txt', dir: false, modified: '16.12.2026 21:03' },
    { id: 'f4', name: 'README.txt', dir: false, modified: '12.12.2026 09:05' }
  ];
}
function newCast() { return { tech: 0, quality: 50, audio: false, monitor: 'display1', outbound: false }; }
function newDevices() {
  return {
    pixel8: {
      id: 'pixel8', name: 'Pixel 8', online: true, paired: true, supportsCast: true, blocked: false, shared: true,
      draft: '',
      messages: [
        msg(false, 'Hey! Could you send me the photos from the trip?'),
        msg(true, "Sure — I'll share the folder now."),
        msg(false, 'Got it, thanks! 📷'),
        msg(true, 'Let me know if you need anything else.')
      ],
      files: newFiles(), cast: newCast()
    },
    pixel9: {
      id: 'pixel9', name: 'Pixel 9', online: true, paired: false, supportsCast: true, blocked: false, shared: false,
      draft: '', messages: [], files: newFiles(), cast: newCast()
    },
    thinkpad: {
      id: 'thinkpad', name: 'ThinkPad', online: true, paired: true, supportsCast: true, blocked: false, shared: false,
      draft: '',
      messages: [
        msg(false, 'Ready for the demo?'),
        msg(true, 'Yes — opening the cast tab now.')
      ],
      files: newFiles(), cast: newCast()
    },
    galaxytab: {
      id: 'galaxytab', name: 'Galaxy Tab', online: false, paired: true, supportsCast: false, blocked: false, shared: false,
      draft: '',
      messages: [msg(false, 'Call me when you are back.')],
      files: newFiles(), cast: newCast()
    }
  };
}

const state = {
  lang: 'en',
  theme: 'dark',
  selfName: 'PC',
  startup: false,
  view: 'devices',
  section: 'chat',
  connected: 'pixel8',
  connecting: null,
  settingsOpen: false,
  scrollChat: true,
  clipboardStatus: null,
  nameDraft: 'PC',
  deviceNameSaved: false,
  nameError: null,
  devices: newDevices()
};

let toastTimer = null;
let connectTimer = null;
let castReadyTimer = null;
let clipboardBusyTimer = null;
let clipboardClearTimer = null;
let popup = null;
let dialog = null;

function t(key, ...args) {
  const value = STR[state.lang][key];
  if (typeof value === 'function') return value(...args);
  return value;
}
function esc(value) {
  return String(value).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
}
function byId(id) { return document.getElementById(id); }
function colorFor(label) {
  if (POSITIVE_LABELS.has(label)) return 'var(--action-positive)';
  if (NEGATIVE_LABELS.has(label)) return 'var(--action-negative)';
  return 'var(--text-muted)';
}
function monitorLabel(id) { return id === 'display2' ? t('m2') : id === 'all' ? t('mAll') : t('m1'); }

// ---------------------------------------------------------------------------------------
// Preferences (only the settings the real app keeps on this device)
// ---------------------------------------------------------------------------------------
function loadPrefs() {
  try {
    const prefs = JSON.parse(localStorage.getItem('mesh-preview-prefs') || 'null');
    if (!prefs) return;
    if (prefs.theme === 'light' || prefs.theme === 'dark') state.theme = prefs.theme;
    if (prefs.lang === 'ru' || prefs.lang === 'en') state.lang = prefs.lang;
    if (typeof prefs.selfName === 'string' && prefs.selfName.trim()) {
      state.selfName = prefs.selfName.trim().slice(0, 64);
      state.nameDraft = state.selfName;
    }
    if (typeof prefs.startup === 'boolean') state.startup = prefs.startup;
  } catch (_) { /* storage can be disabled; the preview still works */ }
}
function savePrefs() {
  try {
    localStorage.setItem('mesh-preview-prefs', JSON.stringify({
      theme: state.theme, lang: state.lang, selfName: state.selfName, startup: state.startup
    }));
  } catch (_) { /* ignore */ }
}

// ---------------------------------------------------------------------------------------
// Toast, popup menus, dialogs
// ---------------------------------------------------------------------------------------
function showToast(text) {
  const toast = byId('toast');
  toast.textContent = text;
  toast.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { toast.hidden = true; toastTimer = null; }, 2200);
}

function dismissPopup() {
  if (!popup) return;
  const previous = popup;
  popup = null;
  previous.card.remove();
  document.querySelectorAll('.is-highlighted').forEach(el => el.classList.remove('is-highlighted'));
  if (previous.onDismiss) previous.onDismiss();
}

function makeMenuItem(item) {
  const button = document.createElement('button');
  button.type = 'button';
  button.className = 'menu-item';
  button.setAttribute('role', 'menuitem');
  button.textContent = item.label;
  if (item.color) button.style.color = item.color;
  if (item.disabled) button.disabled = true;
  if (item.selected) button.classList.add('selected');
  if (!item.disabled) {
    button.addEventListener('click', event => {
      event.stopPropagation();
      dismissPopup();
      if (item.onSelect) item.onSelect();
    });
  }
  return button;
}

/**
 * items: [{ label, color?, disabled?, selected?, onSelect? }]
 * opts:  { mode?: 'center' | 'dropdown', anchor?, width?, dividers?, onDismiss? }
 */
function showMenu(items, opts) {
  opts = opts || {};
  dismissPopup();
  const layer = byId('popup-layer');
  const card = document.createElement('div');
  card.className = 'menu-card ' + (opts.mode === 'dropdown' ? 'dropdown' : 'center');
  card.setAttribute('role', 'menu');
  items.forEach((item, index) => {
    if (index > 0 && opts.dividers !== false) {
      const line = document.createElement('div');
      line.className = 'menu-divider';
      card.appendChild(line);
    }
    card.appendChild(makeMenuItem(item));
  });
  layer.appendChild(card);
  popup = { card, onDismiss: opts.onDismiss };
  if (opts.mode === 'dropdown' && opts.anchor) {
    const app = byId('app').getBoundingClientRect();
    const rect = opts.anchor.getBoundingClientRect();
    let left = rect.left - app.left;
    let top = rect.bottom - app.top + 2;
    const width = opts.width || rect.width;
    if (left + width > app.width - 4) left = app.width - 4 - width;
    if (left < 4) left = 4;
    if (top + card.offsetHeight > app.height - 4) top = Math.max(4, rect.top - app.top - card.offsetHeight - 2);
    card.style.left = Math.round(left) + 'px';
    card.style.top = Math.round(top) + 'px';
    card.style.width = Math.round(width) + 'px';
  }
}

function closeDialog() {
  if (!dialog) return;
  byId('dialog-layer').innerHTML = '';
  dialog = null;
}

/**
 * Draws the same dark modal as DarkDialog.cs: title, message, optional input, text buttons
 * on the right. Callers answer PositiveClicked / NegativeClicked themselves.
 */
function showDialog(opts) {
  if (dialog) closeDialog();
  const hasInput = Object.prototype.hasOwnProperty.call(opts, 'input');
  let inputHtml = '';
  if (hasInput) {
    if (opts.multiline) {
      inputHtml = `<textarea class="dialog-input" spellcheck="false">${esc(opts.input || '')}</textarea>`;
    } else if (opts.code) {
      inputHtml = `<input class="dialog-input code" type="text" inputmode="numeric" autocomplete="one-time-code" maxlength="6" value="${esc(opts.input || '')}">`;
    } else {
      inputHtml = `<input class="dialog-input" type="text" autocomplete="off" spellcheck="false" value="${esc(opts.input || '')}">`;
    }
  }
  const negative = opts.negative
    ? `<button type="button" class="dialog-btn" data-dialog-negative style="color:${colorFor(opts.negative)}">${esc(opts.negative)}</button>` : '';
  const positive = opts.positive
    ? `<button type="button" class="dialog-btn" data-dialog-positive style="color:${colorFor(opts.positive)}">${esc(opts.positive)}</button>` : '';
  const layer = byId('dialog-layer');
  layer.innerHTML = `<div class="dialog-scrim">
    <div class="dialog-card" role="alertdialog" aria-modal="true" aria-labelledby="dialog-title">
      <div class="dialog-body">
        <h3 class="dialog-title" id="dialog-title">${esc(opts.title || '')}</h3>
        ${opts.message ? `<p class="dialog-message">${esc(opts.message)}</p>` : ''}
        ${inputHtml}
        <p class="dialog-hint" id="dialog-hint"${opts.hint ? '' : ' hidden'}>${esc(opts.hint || '')}</p>
      </div>
      <div class="dialog-actions">${negative}${positive}</div>
    </div>
  </div>`;
  const scrim = layer.querySelector('.dialog-scrim');
  const input = layer.querySelector('.dialog-input');
  dialog = Object.assign({}, opts, { input });
  const negativeButton = layer.querySelector('[data-dialog-negative]');
  const positiveButton = layer.querySelector('[data-dialog-positive]');
  if (negativeButton) negativeButton.addEventListener('click', () => {
    if (!dialog) return;
    if (dialog.onNegative) dialog.onNegative(); else closeDialog();
  });
  if (positiveButton) positiveButton.addEventListener('click', () => {
    if (!dialog) return;
    if (dialog.onPositive) dialog.onPositive(); else closeDialog();
  });
  scrim.addEventListener('keydown', event => {
    if (event.key === 'Escape') {
      event.preventDefault();
      event.stopPropagation();
      if (!dialog) return;
      if (dialog.onNegative) dialog.onNegative(); else closeDialog();
    } else if (event.key === 'Enter' && event.target.classList.contains('dialog-input') && !event.isComposing) {
      if (event.target.tagName === 'TEXTAREA' && event.shiftKey) return;
      event.preventDefault();
      if (!dialog) return;
      if (dialog.onPositive) dialog.onPositive(); else closeDialog();
    }
  });
  if (opts.code && input) {
    input.addEventListener('input', () => { input.value = input.value.replace(/\D/g, '').slice(0, 6); });
  }
  if (input) {
    input.focus();
    if (opts.selectAll) input.select();
  } else if (negativeButton) {
    negativeButton.focus();
  } else if (positiveButton) {
    positiveButton.focus();
  }
}

function setDialogHint(text, isError) {
  const hint = byId('dialog-layer').querySelector('.dialog-hint');
  if (!hint) return;
  hint.textContent = text || '';
  hint.hidden = !text;
  hint.classList.toggle('error', !!isError);
}

function showAlert(title, message) {
  showDialog({ title, message, positive: t('ok'), negative: null, onPositive: closeDialog });
}

// ---------------------------------------------------------------------------------------
// State helpers
// ---------------------------------------------------------------------------------------
function isConnected(id) { return state.connected === id; }
function stateLabel(d) {
  if (state.connected === d.id) return t('connected');
  if (state.connecting === d.id) return t('connecting');
  return d.paired ? t('trusted') : t('available');
}
function stateOptionsFor(d) {
  const current = stateLabel(d);
  const other = (state.connecting === d.id || state.connected === d.id)
    ? (d.paired ? t('trusted') : t('available'))
    : t('connected');
  return [current, other];
}
function connectionStatus(d) {
  if (state.connected === d.id) return { key: 'conn_connected', color: 'var(--conn-connected)', live: true };
  if (state.connecting === d.id) return { key: 'conn_connecting', color: 'var(--conn-disconnected)', live: false };
  if (!d.paired) return d.supportsCast
    ? { key: 'conn_available', color: 'var(--conn-connected)', live: false }
    : { key: 'conn_unpaired', color: 'var(--conn-unpaired)', live: false };
  return d.online
    ? { key: 'conn_disconnect', color: 'var(--conn-disconnected)', live: false }
    : { key: 'conn_offline', color: 'var(--conn-offline)', live: false };
}

// ---------------------------------------------------------------------------------------
// Rendering
// ---------------------------------------------------------------------------------------
function render() {
  document.documentElement.lang = state.lang;
  document.documentElement.dataset.theme = state.theme;
  document.querySelectorAll('[data-i18n]').forEach(el => { el.textContent = t(el.dataset.i18n); });
  byId('gear-devices').setAttribute('aria-label', t('settings'));
  byId('gear-device').setAttribute('aria-label', t('settings'));
  byId('settings-x').setAttribute('aria-label', t('close'));
  byId('devices-page').hidden = state.view !== 'devices';
  byId('device-page').hidden = state.view === 'devices';
  byId('settings-overlay').hidden = !state.settingsOpen;
  renderDeviceList();
  if (state.view !== 'devices') renderDevicePage();
  renderSettings();
}

function renderDeviceList() {
  const list = Object.values(state.devices).filter(d => !d.blocked).sort((a, b) => a.name.localeCompare(b.name));
  const container = byId('device-list');
  if (!list.length) {
    container.innerHTML = `<div class="empty-line">${esc(t('noDevices'))}</div>`;
    return;
  }
  container.innerHTML = list.map(d => `
    <div class="device-row" role="listitem" data-device="${d.id}">
      <button type="button" class="row-hit" data-open-device="${d.id}" aria-label="${esc(d.name + ' — ' + stateLabel(d))}">
        <span class="status-dot${d.online ? ' online' : ''}" aria-hidden="true"></span>
        <span class="row-name">${esc(d.name)}</span>
      </button>
      ${d.supportsCast
        ? `<button type="button" class="cast-btn" data-cast-menu="${d.id}" aria-label="${esc(t('castAvailable'))}" title="${esc(t('castAvailable'))}"><svg aria-hidden="true"><use href="#i-cast"></use></svg></button>`
        : '<span aria-hidden="true"></span>'}
      <button type="button" class="state-btn" data-state-menu="${d.id}" aria-haspopup="menu" aria-label="${esc(t('stateAria'))}"><span>${esc(stateLabel(d))}</span><span class="caret" aria-hidden="true">▾</span></button>
    </div>`).join('');
}

function renderDevicePage() {
  const d = state.devices[state.view];
  if (!d) return;
  byId('device-name').textContent = d.name;
  const status = connectionStatus(d);
  const label = byId('conn-label');
  label.textContent = t(status.key);
  label.style.color = status.color;
  byId('conn-stripe').style.background = status.live ? 'var(--conn-connected)' : 'transparent';
  document.querySelectorAll('.tab').forEach(tab => {
    const active = tab.dataset.tab === state.section;
    tab.classList.toggle('active', active);
    tab.setAttribute('aria-selected', String(active));
    tab.textContent = t(tab.dataset.tab);
  });
  byId('chat-section').hidden = state.section !== 'chat';
  byId('shared-section').hidden = state.section !== 'shared';
  byId('cast-section').hidden = state.section !== 'cast';
  renderChat();
  renderShared();
  renderCast();
}

function renderChat() {
  const d = state.devices[state.view];
  if (!d) return;
  const chat = byId('chat-messages');
  chat.innerHTML = d.messages.length
    ? d.messages.map(m => `<div class="chat-row${m.own ? ' own' : ''}"><button type="button" class="bubble${m.own ? ' own' : ''}" data-msg="${m.id}">${esc(m.text)}</button></div>`).join('')
    : `<div class="chat-empty">${esc(t('noMessages'))}</div>`;
  const active = state.connected === d.id;
  const input = byId('chat-input');
  input.disabled = !active;
  input.placeholder = t('messagePlaceholder');
  input.setAttribute('aria-label', t('messageAria'));
  if (input.value !== d.draft) input.value = d.draft;
  byId('send-btn').disabled = !active;
  byId('send-btn').textContent = t('send');
  const hint = byId('not-connected');
  hint.hidden = active;
  hint.textContent = t('notConnectedHint');
  byId('get-clipboard').textContent = t('getClipboard');
  byId('clipboard-status').textContent = state.clipboardStatus && state.clipboardStatus.id === d.id ? t(state.clipboardStatus.key) : '';
  autoGrowChat();
  if (state.scrollChat) {
    chat.scrollTop = chat.scrollHeight;
    state.scrollChat = false;
  }
}

function renderShared() {
  const d = state.devices[state.view];
  if (!d) return;
  byId('local-folder-name').textContent = '../mesh-' + state.selfName;
  byId('share-label').textContent = t('share');
  const share = byId('share-toggle');
  share.setAttribute('aria-pressed', String(!!d.shared));
  share.setAttribute('aria-label', t('share'));
  byId('shared-name-heading').textContent = t('name');
  byId('shared-modified-heading').textContent = t('modified');
  const files = [...d.files].sort((a, b) => (Number(b.dir) - Number(a.dir)) || a.name.localeCompare(b.name));
  byId('file-list').innerHTML = files.map(f => `
    <div class="file-row" role="button" tabindex="0" data-file-id="${f.id}" aria-label="${esc(f.name)}" title="${esc(t('fileHint'))}">
      <span class="file-name">${esc(f.name)}</span>
      <span class="file-modified">${esc(f.modified)}</span>
      <span class="file-more" role="button" tabindex="0" data-file-more="${f.id}" aria-label="${esc(t('fileMenuAria', f.name))}" title="${esc(t('fileMenuAria', f.name))}">⋯</span>
    </div>`).join('');
  const empty = byId('file-empty');
  empty.hidden = files.length > 0;
  empty.textContent = t('folderEmpty');
}

function renderCast() {
  const d = state.devices[state.view];
  if (!d) return;
  const tech = d.cast.tech;
  const techNames = ['Mesh', 'Google Cast', 'Miracast'];
  const connected = state.connected === d.id && d.supportsCast;
  let html = `<button type="button" class="select-btn" data-action="tech-menu" aria-haspopup="listbox" aria-label="${esc(t('castTechAria'))}"><span>${techNames[tech]}</span><span class="select-caret" aria-hidden="true">▾</span></button>`;
  if (tech !== 0) {
    html += `<p class="cast-state">${esc(t(tech === 1 ? 'unsupportedGoogle' : 'unsupportedMiracast'))}</p>`;
  } else if (!connected) {
    html += `<p class="cast-state">${esc(t('connectToCast', d.name))}</p>`;
  } else {
    const out = d.cast.outbound;
    html += `<p class="cast-state">${esc(out ? t('thisIsSent', d.name) : t('thisCanBeShown', d.name))}</p>`;
    html += `<button type="button" class="text-btn cast-start-btn" data-action="toggle-cast">${esc(out ? t('stopCasting') : t('castThisScreen'))}</button>`;
    html += `<div class="cast-controls">
      <label class="cast-label" for="outbound-quality" id="outbound-quality-label">${esc(t('quality', d.cast.quality))}</label>
      <input id="outbound-quality" type="range" min="0" max="100" step="1" value="${d.cast.quality}" aria-label="${esc(t('qualityAria'))}">
      <div class="cast-field-label">${esc(t('screenToShare'))}</div>
      <button type="button" class="select-btn" data-action="monitor-menu" aria-haspopup="listbox" aria-label="${esc(t('monitorAria'))}"><span>${esc(monitorLabel(d.cast.monitor))}</span><span class="select-caret" aria-hidden="true">▾</span></button>
      <label class="cast-check"><input type="checkbox" id="outbound-audio"${d.cast.audio ? ' checked' : ''}><span>${esc(t('castSound'))}</span></label>
    </div>`;
  }
  byId('cast-body').innerHTML = html;
}

function updateNameUI() {
  const save = byId('save-device-name');
  const message = byId('device-name-error');
  const trimmed = state.nameDraft.trim();
  save.disabled = trimmed.length === 0 || trimmed === state.selfName;
  save.textContent = state.deviceNameSaved ? t('saved') : t('save');
  if (state.deviceNameSaved) {
    message.textContent = t('nameSaved');
    message.style.color = 'var(--action-positive)';
  } else if (state.nameError === 'invalid') {
    message.textContent = t('nameInvalid');
    message.style.color = 'var(--action-negative)';
  } else {
    message.textContent = '';
    message.style.color = 'var(--text-secondary)';
  }
}

function renderSettings() {
  byId('lang-ru').setAttribute('aria-pressed', String(state.lang === 'ru'));
  byId('lang-en').setAttribute('aria-pressed', String(state.lang === 'en'));
  byId('theme-dark').setAttribute('aria-pressed', String(state.theme === 'dark'));
  byId('theme-light').setAttribute('aria-pressed', String(state.theme === 'light'));
  byId('startup').checked = state.startup;
  const nameInput = byId('settings-device-name');
  if (nameInput.value !== state.nameDraft) nameInput.value = state.nameDraft;
  updateNameUI();
  const blocked = Object.values(state.devices).filter(d => d.blocked).sort((a, b) => a.name.localeCompare(b.name));
  byId('blocked-list').innerHTML = blocked.length
    ? blocked.map(d => `<div class="blocked-row"><span class="blocked-name">${esc(d.name)}</span><button type="button" class="text-btn unblock-btn" data-unblock="${d.id}">${esc(t('remove'))}</button></div>`).join('')
    : `<div class="muted-line">${esc(t('noBlocked'))}</div>`;
}

// ---------------------------------------------------------------------------------------
// Devices and connection flow
// ---------------------------------------------------------------------------------------
function stopCastSilently(d) {
  if (!d.cast.outbound) return;
  d.cast.outbound = false;
  clearTimeout(castReadyTimer);
  castReadyTimer = null;
}

function openDevice(id) {
  const d = state.devices[id];
  if (!d) return;
  if (!d.paired) { startConnect(id); return; }
  dismissPopup();
  state.view = id;
  state.section = 'chat';
  state.scrollChat = true;
  state.clipboardStatus = null;
  state.settingsOpen = false;
  render();
}

function goHome() {
  dismissPopup();
  if (dialog) closeDialog();
  state.view = 'devices';
  state.section = 'chat';
  state.clipboardStatus = null;
  state.settingsOpen = false;
  render();
}

function openSettings() {
  dismissPopup();
  state.settingsOpen = true;
  state.nameDraft = state.selfName;
  state.deviceNameSaved = false;
  state.nameError = null;
  render();
  byId('settings-close').focus();
}

function startConnect(id) {
  if (state.connecting) return;
  const d = state.devices[id];
  if (!d || state.connected === id) return;
  if (state.connected) {
    stopCastSilently(state.devices[state.connected]);
    state.connected = null;
  }
  clearTimeout(connectTimer);
  connectTimer = null;
  state.connecting = id;
  state.clipboardStatus = null;
  state.scrollChat = true;
  render();
  if (!d.online) {
    connectTimer = setTimeout(() => {
      connectTimer = null;
      state.connecting = null;
      render();
      showToast(t('cannotReach', d.name));
    }, 900);
    return;
  }
  if (d.paired) {
    connectTimer = setTimeout(() => {
      connectTimer = null;
      state.connecting = null;
      state.connected = id;
      render();
      showToast(t('connectedTrusted', d.name));
    }, 750);
    return;
  }
  // First-time pairing: the app shows a connecting dialog, then asks for the peer's code.
  showDialog({
    title: t('connecting'), message: t('connectingTo', d.name), positive: null, negative: t('cancel'),
    onNegative: () => {
      clearTimeout(connectTimer);
      connectTimer = null;
      closeDialog();
      state.connecting = null;
      render();
    }
  });
  connectTimer = setTimeout(() => {
    connectTimer = null;
    closeDialog();
    showPinDialog(id);
  }, 900);
}

function showPinDialog(id) {
  const d = state.devices[id];
  showDialog({
    title: t('enterCode'), message: t('codeFrom', d.name), input: '', code: true,
    positive: t('submit'), negative: t('cancel'), hint: t('previewCodeHint'),
    onPositive: () => {
      const input = byId('dialog-layer').querySelector('.dialog-input');
      const code = (input && input.value || '').trim();
      if (code.length < 6) {
        setDialogHint(t('enterSixDigits'), true);
        if (input) input.focus();
        return;
      }
      closeDialog();
      state.connecting = null;
      d.paired = true;
      state.connected = id;
      state.view = id;
      state.section = 'chat';
      state.scrollChat = true;
      render();
      showToast(t('pairedWith', d.name));
    },
    onNegative: () => {
      closeDialog();
      state.connecting = null;
      render();
    }
  });
  const input = byId('dialog-layer').querySelector('.dialog-input');
  if (input) input.focus();
}

function disconnectDevice(id) {
  if (state.connecting === id) {
    clearTimeout(connectTimer);
    connectTimer = null;
    closeDialog();
    state.connecting = null;
    render();
    return;
  }
  if (state.connected !== id) return;
  stopCastSilently(state.devices[id]);
  state.connected = null;
  state.clipboardStatus = null;
  render();
}

function chooseState(id, option) {
  const d = state.devices[id];
  if (!d) return;
  if (option === stateLabel(d)) return;
  if (option === t('connected')) startConnect(id);
  else disconnectDevice(id);
}

function confirmUnpair(id) {
  const d = state.devices[id];
  if (!d) return;
  showDialog({
    title: t('unpair'), message: t('removePairing', d.name), positive: t('unpair'), negative: t('cancel'),
    onPositive: () => {
      closeDialog();
      if (state.connected === id) { stopCastSilently(d); state.connected = null; }
      if (state.connecting === id) { clearTimeout(connectTimer); connectTimer = null; state.connecting = null; }
      d.paired = false;
      state.clipboardStatus = null;
      if (state.view === id) state.view = 'devices';
      render();
      showToast(t('unpairedToast', d.name));
    },
    onNegative: closeDialog
  });
}

function confirmBlacklist(id) {
  const d = state.devices[id];
  if (!d) return;
  showDialog({
    title: t('blacklist'), message: t('blockQuestion', d.name), positive: t('block'), negative: t('cancel'),
    onPositive: () => {
      closeDialog();
      if (state.connected === id) { stopCastSilently(d); state.connected = null; }
      if (state.connecting === id) { clearTimeout(connectTimer); connectTimer = null; state.connecting = null; }
      d.blocked = true;
      d.paired = false;
      state.clipboardStatus = null;
      if (state.view === id) state.view = 'devices';
      render();
      showToast(t('blockedToast', d.name));
    },
    onNegative: closeDialog
  });
}

function openStateMenu(id, anchor) {
  const d = state.devices[id];
  if (!d) return;
  const current = stateLabel(d);
  showMenu(stateOptionsFor(d).map(option => ({
    label: option,
    selected: option === current,
    onSelect: () => chooseState(id, option)
  })), { mode: 'dropdown', anchor, width: 112, dividers: false });
}

function openCastMenu(id) {
  const d = state.devices[id];
  if (!d) return;
  const enabled = state.connected === id && d.supportsCast;
  showMenu([{
    label: 'Mesh',
    color: enabled ? 'var(--text-primary)' : 'var(--text-secondary)',
    disabled: !enabled,
    onSelect: () => toggleCast(id)
  }], { mode: 'center' });
}

function openDeviceMenu(id, row) {
  const d = state.devices[id];
  if (!d) return;
  const items = [];
  if (d.paired) items.push({ label: t('unpair'), color: colorFor(t('unpair')), onSelect: () => confirmUnpair(id) });
  items.push({ label: t('blacklist'), color: 'var(--text-muted)', onSelect: () => confirmBlacklist(id) });
  showMenu(items, { mode: 'center', onDismiss: () => row.classList.remove('is-highlighted') });
  row.classList.add('is-highlighted');
}

// ---------------------------------------------------------------------------------------
// Casting flow
// ---------------------------------------------------------------------------------------
function startCast(id) {
  const d = state.devices[id];
  if (!d || state.connected !== id || !d.supportsCast || d.cast.outbound) return;
  clearTimeout(castReadyTimer);
  d.cast.outbound = true;
  render();
  showToast(t('waitingFor', d.name));
  castReadyTimer = setTimeout(() => {
    castReadyTimer = null;
    const current = state.devices[id];
    if (!current || state.connected !== id || !current.cast.outbound) return;
    showToast(t('sharingScreen'));
  }, 1200);
}

function stopCast(id) {
  const d = state.devices[id];
  if (!d || !d.cast.outbound) return;
  d.cast.outbound = false;
  clearTimeout(castReadyTimer);
  castReadyTimer = null;
  render();
  showToast(t('castStopped'));
}

function toggleCast(id) {
  const d = state.devices[id];
  if (!d) return;
  if (d.cast.outbound) stopCast(id); else startCast(id);
}

function showTechMenu(anchor) {
  const d = state.devices[state.view];
  if (!d) return;
  const available = state.connected === d.id && d.supportsCast;
  const names = ['Mesh', 'Google Cast', 'Miracast'];
  showMenu(names.map((label, index) => ({
    label,
    selected: d.cast.tech === index,
    color: index === 0 && available ? 'var(--text-primary)' : 'var(--text-secondary)',
    onSelect: () => {
      if (d.cast.tech === index) return;
      d.cast.tech = index;
      renderCast();
    }
  })), { mode: 'dropdown', anchor, dividers: false });
}

function showMonitorMenu(anchor) {
  const d = state.devices[state.view];
  if (!d) return;
  showMenu(['display1', 'display2', 'all'].map(id => ({
    label: monitorLabel(id),
    selected: d.cast.monitor === id,
    onSelect: () => {
      if (d.cast.monitor === id) return;
      d.cast.monitor = id;
      renderCast();
    }
  })), { mode: 'dropdown', anchor, dividers: false });
}

// ---------------------------------------------------------------------------------------
// Chat
// ---------------------------------------------------------------------------------------
const chatInput = byId('chat-input');
function autoGrowChat() {
  chatInput.style.height = 'auto';
  chatInput.style.height = Math.min(chatInput.scrollHeight, 110) + 'px';
}

function sendMessage() {
  const d = state.devices[state.view];
  if (!d || state.connected !== d.id) return;
  const text = chatInput.value;
  if (!text) return;
  d.messages.push({ id: nextMsgId++, own: true, text });
  d.draft = '';
  chatInput.value = '';
  state.scrollChat = true;
  autoGrowChat();
  renderChat();
}

function copyText(text) {
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      navigator.clipboard.writeText(text).then(() => showToast(t('copied'))).catch(() => showToast(t('copyFailed')));
    } else {
      showToast(t('copyFailed'));
    }
  } catch (_) { showToast(t('copyFailed')); }
}

function openBubbleMenu(message, bubble) {
  const items = [{ label: t('copy'), onSelect: () => copyText(message.text) }];
  if (message.own) {
    items.push({ label: t('edit'), onSelect: () => openEditDialog(message) });
    items.push({ label: t('delete'), color: 'var(--action-negative)', onSelect: () => confirmDeleteMessage(message) });
  }
  showMenu(items, { mode: 'center', onDismiss: () => bubble.classList.remove('is-highlighted') });
  bubble.classList.add('is-highlighted');
}

function openEditDialog(message) {
  showDialog({
    title: t('editMessage'), message: '', input: message.text, multiline: true, selectAll: true,
    positive: t('save'), negative: t('cancel'),
    onPositive: () => {
      const input = byId('dialog-layer').querySelector('.dialog-input');
      const value = input ? input.value : '';
      closeDialog();
      if (value && value !== message.text) {
        message.text = value;
        renderChat();
      }
    },
    onNegative: closeDialog
  });
}

function confirmDeleteMessage(message) {
  showDialog({
    title: t('deleteMessage'), message: t('deleteMessageQuestion'),
    positive: t('delete'), negative: t('cancel'),
    onPositive: () => {
      const d = state.devices[state.view];
      if (d) d.messages = d.messages.filter(m => m.id !== message.id);
      closeDialog();
      renderChat();
    },
    onNegative: closeDialog
  });
}

function requestClipboard() {
  const d = state.devices[state.view];
  if (!d || clipboardBusyTimer) return;
  if (state.connected !== d.id) {
    state.clipboardStatus = { id: d.id, key: 'connectToDeviceFirst' };
    renderChat();
    return;
  }
  const button = byId('get-clipboard');
  button.disabled = true;
  state.clipboardStatus = { id: d.id, key: 'gettingClipboard' };
  renderChat();
  clipboardBusyTimer = setTimeout(() => {
    clipboardBusyTimer = null;
    const currentButton = byId('get-clipboard');
    if (currentButton) currentButton.disabled = false;
    if (state.view !== d.id || state.connected !== d.id) return;
    const sample = state.lang === 'ru'
      ? 'Пример текста из буфера обмена на Pixel 8'
      : 'Example text from the Pixel 8 clipboard';
    try {
      if (navigator.clipboard && navigator.clipboard.writeText) navigator.clipboard.writeText(sample).catch(() => {});
    } catch (_) { /* the status message still explains what happened */ }
    state.clipboardStatus = { id: d.id, key: 'clipboardReceived' };
    renderChat();
    clearTimeout(clipboardClearTimer);
    clipboardClearTimer = setTimeout(() => {
      clipboardClearTimer = null;
      if (state.clipboardStatus && state.clipboardStatus.id === d.id) {
        state.clipboardStatus = null;
        if (state.view === d.id) renderChat();
      }
    }, 3000);
  }, 700);
}

// ---------------------------------------------------------------------------------------
// Shared folder
// ---------------------------------------------------------------------------------------
function fileById(id) {
  const d = state.devices[state.view];
  return d ? d.files.find(f => f.id === id) : null;
}

function openFileMenu(id, anchor) {
  const f = fileById(id);
  if (!f) return;
  showMenu([
    { label: t('rename'), onSelect: () => openRenameDialog(id) },
    { label: t('delete'), color: 'var(--action-negative)', onSelect: () => confirmDeleteFile(id) }
  ], { mode: 'center' });
  const row = anchor && anchor.closest ? anchor.closest('.file-row') : null;
  if (row) row.classList.add('is-highlighted');
}

function openFileMessage() {
  showAlert(t('sharedDialog'), t('openUnavailable'));
}

function openRenameDialog(id) {
  const f = fileById(id);
  if (!f) return;
  showDialog({
    title: t('rename'), message: '', input: f.name, selectAll: true,
    positive: t('save'), negative: t('cancel'),
    onPositive: () => {
      const input = byId('dialog-layer').querySelector('.dialog-input');
      const name = (input ? input.value : '').trim();
      if (!name || name === '.' || name === '..' || /[<>:"/\\|?*\x00-\x1f]/.test(name) || name.length > 255) {
        closeDialog();
        showAlert(t('rename'), t('invalidFileName'));
        return;
      }
      const d = state.devices[state.view];
      if (d && d.files.some(other => other.id !== id && other.name.toLowerCase() === name.toLowerCase())) {
        closeDialog();
        showAlert(t('rename'), t('fileExists'));
        return;
      }
      f.name = name;
      closeDialog();
      renderShared();
    },
    onNegative: closeDialog
  });
}

function confirmDeleteFile(id) {
  const f = fileById(id);
  if (!f) return;
  showDialog({
    title: t('deleteFileTitle', f.name), message: t('deleteFileMessage'),
    positive: t('delete'), negative: t('cancel'),
    onPositive: () => {
      const d = state.devices[state.view];
      if (d) d.files = d.files.filter(other => other.id !== id);
      closeDialog();
      renderShared();
    },
    onNegative: closeDialog
  });
}

function setLanguage(lang) {
  if (state.lang === lang) return;
  state.lang = lang;
  state.nameDraft = state.selfName;
  state.deviceNameSaved = false;
  state.nameError = null;
  state.clipboardStatus = null;
  savePrefs();
  render();
}

function setTheme(theme) {
  if (state.theme === theme) return;
  state.theme = theme;
  savePrefs();
  render();
}

// ---------------------------------------------------------------------------------------
// Event wiring
// ---------------------------------------------------------------------------------------
byId('home-title').addEventListener('click', goHome);
byId('device-home').addEventListener('click', goHome);
byId('gear-devices').addEventListener('click', openSettings);
byId('gear-device').addEventListener('click', openSettings);

const deviceList = byId('device-list');
deviceList.addEventListener('click', event => {
  const stateButton = event.target.closest('[data-state-menu]');
  if (stateButton) { openStateMenu(stateButton.dataset.stateMenu, stateButton); return; }
  const castButton = event.target.closest('[data-cast-menu]');
  if (castButton) { openCastMenu(castButton.dataset.castMenu); return; }
  const row = event.target.closest('.device-row');
  if (row) openDevice(row.dataset.device);
});
deviceList.addEventListener('contextmenu', event => {
  const row = event.target.closest('.device-row');
  if (!row) return;
  event.preventDefault();
  openDeviceMenu(row.dataset.device, row);
});

document.querySelectorAll('.tab').forEach(tab => {
  tab.addEventListener('click', () => {
    if (state.section === tab.dataset.tab) return;
    state.section = tab.dataset.tab;
    if (state.section === 'chat') state.scrollChat = true;
    render();
  });
});

chatInput.addEventListener('input', () => {
  const d = state.devices[state.view];
  if (d) d.draft = chatInput.value;
  autoGrowChat();
});
chatInput.addEventListener('keydown', event => {
  if (event.key === 'Enter' && !event.shiftKey && !event.isComposing) {
    event.preventDefault();
    sendMessage();
  }
});
byId('send-btn').addEventListener('click', sendMessage);
byId('chat-messages').addEventListener('click', event => {
  const bubble = event.target.closest('.bubble');
  if (!bubble) return;
  const d = state.devices[state.view];
  if (!d) return;
  const message = d.messages.find(m => m.id === Number(bubble.dataset.msg));
  if (message) openBubbleMenu(message, bubble);
});
byId('get-clipboard').addEventListener('click', requestClipboard);

byId('share-toggle').addEventListener('click', () => {
  const d = state.devices[state.view];
  if (!d) return;
  d.shared = !d.shared;
  renderShared();
  showToast(d.shared ? t('sharingOn', d.name) : t('sharingOff', d.name));
});

const fileList = byId('file-list');
fileList.addEventListener('click', event => {
  const more = event.target.closest('[data-file-more]');
  if (more) { event.stopPropagation(); openFileMenu(more.dataset.fileMore, more); }
});
fileList.addEventListener('dblclick', event => {
  if (event.target.closest('[data-file-more]')) return;
  const row = event.target.closest('.file-row');
  if (row) openFileMessage();
});
fileList.addEventListener('contextmenu', event => {
  const row = event.target.closest('.file-row');
  if (!row) return;
  event.preventDefault();
  openFileMenu(row.dataset.fileId, row);
});
fileList.addEventListener('keydown', event => {
  const more = event.target.closest ? event.target.closest('[data-file-more]') : null;
  if (more) {
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      event.stopPropagation();
      openFileMenu(more.dataset.fileMore, more);
    }
    return;
  }
  const row = event.target.closest('.file-row');
  if (!row || event.target !== row) return;
  if (event.key === 'Enter' || event.key === ' ') {
    event.preventDefault();
    openFileMessage();
  } else if (event.key === 'ContextMenu' || (event.shiftKey && event.key === 'F10')) {
    event.preventDefault();
    openFileMenu(row.dataset.fileId, row);
  }
});

const castBody = byId('cast-body');
castBody.addEventListener('click', event => {
  const button = event.target.closest('[data-action]');
  if (!button) return;
  const d = state.devices[state.view];
  if (!d) return;
  if (button.dataset.action === 'tech-menu') showTechMenu(button);
  else if (button.dataset.action === 'monitor-menu') showMonitorMenu(button);
  else if (button.dataset.action === 'toggle-cast') toggleCast(d.id);
});
castBody.addEventListener('input', event => {
  if (event.target.id !== 'outbound-quality') return;
  const d = state.devices[state.view];
  if (!d) return;
  d.cast.quality = Number(event.target.value);
  const label = byId('outbound-quality-label');
  if (label) label.textContent = t('quality', d.cast.quality);
});
castBody.addEventListener('change', event => {
  if (event.target.id !== 'outbound-audio') return;
  const d = state.devices[state.view];
  if (d) d.cast.audio = event.target.checked;
});

// Settings
byId('settings-close').addEventListener('click', () => { state.settingsOpen = false; render(); });
byId('settings-x').addEventListener('click', () => { state.settingsOpen = false; render(); });
byId('lang-ru').addEventListener('click', () => setLanguage('ru'));
byId('lang-en').addEventListener('click', () => setLanguage('en'));
byId('theme-dark').addEventListener('click', () => setTheme('dark'));
byId('theme-light').addEventListener('click', () => setTheme('light'));
byId('settings-device-name').addEventListener('input', event => {
  state.nameDraft = event.target.value;
  state.deviceNameSaved = false;
  state.nameError = null;
  updateNameUI();
});
byId('save-device-name').addEventListener('click', () => {
  const name = state.nameDraft.trim();
  if (name.length < 1 || name.length > 64) {
    state.nameError = 'invalid';
    state.deviceNameSaved = false;
    updateNameUI();
    return;
  }
  state.selfName = name;
  state.nameDraft = name;
  state.deviceNameSaved = true;
  state.nameError = null;
  savePrefs();
  render();
});
byId('startup').addEventListener('change', event => {
  state.startup = event.target.checked;
  savePrefs();
});
byId('blocked-list').addEventListener('click', event => {
  const button = event.target.closest('[data-unblock]');
  if (!button) return;
  const d = state.devices[button.dataset.unblock];
  if (!d || !d.blocked) return;
  d.blocked = false;
  render();
  showToast(t('unblockedToast', d.name));
});

// Dismiss a popup on the first click anywhere outside its card (the click still reaches the
// page underneath, just like DarkPopup). Escape closes dialogs, menus, settings and finally
// walks back to the Devices page.
document.addEventListener('pointerdown', event => {
  if (!popup) return;
  if (!popup.card.contains(event.target)) dismissPopup();
}, true);
document.addEventListener('keydown', event => {
  if (event.key !== 'Escape') return;
  if (dialog) {
    event.preventDefault();
    if (dialog.onNegative) dialog.onNegative(); else closeDialog();
    return;
  }
  if (popup) { event.preventDefault(); dismissPopup(); return; }
  if (state.settingsOpen) { event.preventDefault(); state.settingsOpen = false; render(); return; }
  if (state.view !== 'devices') { event.preventDefault(); goHome(); }
});
window.addEventListener('resize', () => { dismissPopup(); });

// ---------------------------------------------------------------------------------------
// Authorship badge (shared with the installed Windows app)
// ---------------------------------------------------------------------------------------
function loadSignature() {
  fetch('signature-pointer.html').then(response => {
    if (!response.ok) throw new Error('signature');
    return response.text();
  }).then(html => {
    const fragment = new DOMParser().parseFromString(html, 'text/html');
    const styles = fragment.querySelectorAll('style');
    if (styles[1]) {
      const style = document.createElement('style');
      style.textContent = styles[1].textContent;
      document.head.appendChild(style);
    }
    const badge = byId('authorship');
    const scale = fragment.querySelector('.scale');
    if (badge && scale) badge.innerHTML = scale.outerHTML;
    const script = fragment.querySelector('script');
    if (script) {
      const element = document.createElement('script');
      element.textContent = script.textContent;
      document.body.appendChild(element);
    }
  }).catch(() => {
    const badge = byId('authorship');
    if (badge && !badge.childElementCount) {
      badge.innerHTML = '<a class="badge-fallback" href="https://github.com/murpiano" target="_blank" rel="noopener">Authored by murpiano</a>';
    }
  });
}

loadPrefs();
render();
loadSignature();
