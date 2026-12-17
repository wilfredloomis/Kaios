(function () {
  'use strict';

  var DEFAULT_SPEED_DIAL = [
    { label: 'Google', url: 'https://www.google.com', color: '#4285f4', icon: 'G' },
    { label: 'YouTube', url: 'https://m.youtube.com', color: '#ff0000', icon: 'Y' },
    { label: 'Wikipedia', url: 'https://en.m.wikipedia.org', color: '#636466', icon: 'W' },
    { label: 'Facebook', url: 'https://m.facebook.com', color: '#1877f2', icon: 'f' },
    { label: 'Twitter', url: 'https://mobile.twitter.com', color: '#1da1f2', icon: 't' },
    { label: 'Amazon', url: 'https://www.amazon.com', color: '#ff9900', icon: 'A' },
    { label: 'Reddit', url: 'https://www.reddit.com', color: '#ff4500', icon: 'r' },
    { label: 'GitHub', url: 'https://github.com', color: '#333333', icon: 'G' },
    { label: 'News', url: 'https://news.google.com', color: '#0f9d58', icon: 'N' }
  ];

  var SEARCH_ENGINES = {
    google: { name: 'Google', url: 'https://www.google.com/search?q=' },
    duckduckgo: { name: 'DuckDuckGo', url: 'https://duckduckgo.com/?q=' },
    bing: { name: 'Bing', url: 'https://www.bing.com/search?q=' }
  };

  var bookmarks = [];
  var history = [];
  var settings = {
    searchEngine: 'google',
    dataSaver: false,
    proxyServer: '',
    clearOnExit: false
  };

  var currentPanel = 'speedDial';
  var dom = {};

  function init() {
    cacheDom();
    loadData();
    bindEvents();
    renderSpeedDial();
    updateSoftkeys('Bookmarks', 'Go', 'Menu');
  }

  function cacheDom() {
    dom.urlInput = document.getElementById('urlInput');
    dom.btnClearUrl = document.getElementById('btnClearUrl');
    dom.suggestions = document.getElementById('suggestions');
    dom.suggestionsList = document.getElementById('suggestionsList');
    dom.content = document.getElementById('content');
    dom.speedDial = document.getElementById('speedDial');
    dom.speedDialGrid = document.getElementById('speedDialGrid');
    dom.bookmarksPanel = document.getElementById('bookmarksPanel');
    dom.bookmarksList = document.getElementById('bookmarksList');
    dom.historyPanel = document.getElementById('historyPanel');
    dom.historyList = document.getElementById('historyList');
    dom.downloadsPanel = document.getElementById('downloadsPanel');
    dom.downloadsList = document.getElementById('downloadsList');
    dom.btnDownloads = document.getElementById('btnDownloads');
    dom.settingsPanel = document.getElementById('settingsPanel');
    dom.settingsList = document.getElementById('settingsList');
    dom.btnHome = document.getElementById('btnHome');
    dom.btnBookmarks = document.getElementById('btnBookmarks');
    dom.btnHistory = document.getElementById('btnHistory');
    dom.btnSettings = document.getElementById('btnSettings');
    dom.btnMenu = document.getElementById('btnMenu');
    dom.contextMenu = document.getElementById('contextMenu');
    dom.dialog = document.getElementById('dialog');
    dom.dialogTitle = document.getElementById('dialogTitle');
    dom.dialogInput = document.getElementById('dialogInput');
    dom.dialogInfo = document.getElementById('dialogInfo');
    dom.toast = document.getElementById('toast');
  }

  function loadData() {
    try { var bm = localStorage.getItem('opera_bookmarks'); bookmarks = bm ? JSON.parse(bm) : []; } catch (e) { bookmarks = []; }
    try { var hist = localStorage.getItem('opera_history'); history = hist ? JSON.parse(hist) : []; } catch (e) { history = []; }
    try { var st = localStorage.getItem('opera_settings'); if (st) settings = JSON.parse(st); } catch (e) {}
  }

  function saveData() {
    try { localStorage.setItem('opera_bookmarks', JSON.stringify(bookmarks)); } catch (e) {}
    try { localStorage.setItem('opera_history', JSON.stringify(history)); } catch (e) {}
    try { localStorage.setItem('opera_settings', JSON.stringify(settings)); } catch (e) {}
  }

  function bindEvents() {
    dom.urlInput.addEventListener('focus', function () {
      showSuggestions('');
      updateSoftkeys('Paste', 'Go', 'Cancel');
    });

    dom.urlInput.addEventListener('input', function () {
      var val = this.value.trim();
      dom.btnClearUrl.classList.toggle('hidden', val === '');
      showSuggestions(val);
    });

    dom.urlInput.addEventListener('keydown', function (e) {
      if (e.key === 'Enter') {
        e.preventDefault();
        openUrl(this.value.trim());
        this.blur();
      }
    });

    dom.btnClearUrl.addEventListener('click', function () {
      dom.urlInput.value = '';
      dom.urlInput.focus();
      dom.btnClearUrl.classList.add('hidden');
    });

    dom.btnHome.addEventListener('click', showSpeedDial);
    dom.btnBookmarks.addEventListener('click', showBookmarksPanel);
    dom.btnHistory.addEventListener('click', showHistoryPanel);
    dom.btnDownloads.addEventListener('click', showDownloadsPanel);
    dom.btnSettings.addEventListener('click', showSettingsPanel);
    dom.btnMenu.addEventListener('click', showContextMenu);

    document.getElementById('btnAddBookmark').addEventListener('click', showAddBookmarkDialog);
    document.getElementById('btnClearHistory').addEventListener('click', function () {
      history = [];
      saveData();
      renderHistory();
      showToast('History cleared');
    });

    document.getElementById('ctxBookmarks').addEventListener('click', function () { hideContextMenu(); showBookmarksPanel(); });
    document.getElementById('ctxHistory').addEventListener('click', function () { hideContextMenu(); showHistoryPanel(); });
    document.getElementById('ctxSettings').addEventListener('click', function () { hideContextMenu(); showSettingsPanel(); });
    document.getElementById('ctxDownloads').addEventListener('click', function () { hideContextMenu(); showDownloadsPanel(); });
    document.getElementById('ctxSavePage').addEventListener('click', function () { hideContextMenu(); showDownloadUrlDialog(); });
    document.getElementById('btnDownloadUrl').addEventListener('click', showDownloadUrlDialog);
    document.getElementById('ctxCancel').addEventListener('click', hideContextMenu);
    document.querySelector('.context-overlay').addEventListener('click', hideContextMenu);

    document.getElementById('dialogCancel').addEventListener('click', hideDialog);
    document.getElementById('dialogConfirm').addEventListener('click', handleDialogConfirm);
    document.querySelector('.dialog-overlay').addEventListener('click', hideDialog);

    document.addEventListener('keydown', handleKeyDown);
    document.addEventListener('visibilitychange', function () {
      if (document.hidden && settings.clearOnExit) {
        history = [];
        saveData();
      }
    });
  }

  function handleKeyDown(e) {
    switch (e.key) {
      case 'Backspace':
      case 'EndCall':
        e.preventDefault();
        if (dom.contextMenu.classList.contains('hidden') === false) {
          hideContextMenu();
        } else if (dom.dialog.classList.contains('hidden') === false) {
          hideDialog();
        } else if (currentPanel !== 'speedDial') {
          showSpeedDial();
        }
        break;
      case 'SoftLeft':
        e.preventDefault();
        if (currentPanel === 'speedDial') showBookmarksPanel();
        else showSpeedDial();
        break;
      case 'SoftRight':
        e.preventDefault();
        showContextMenu();
        break;
      case 'Enter':
        e.preventDefault();
        if (document.activeElement === dom.urlInput) {
          openUrl(dom.urlInput.value.trim());
          dom.urlInput.blur();
        }
        break;
    }
  }

  function openUrl(input) {
    if (!input) return;
    var url = sanitizeUrl(input);
    addToHistory(url, input);
    dom.urlInput.value = '';
    dom.btnClearUrl.classList.add('hidden');
    hideSuggestions();

    try {
      window.open(url, '_blank');
    } catch (e) {
      try {
        var a = document.createElement('a');
        a.href = url;
        a.target = '_blank';
        a.click();
      } catch (e2) {
        showToast('Cannot open URL');
      }
    }
  }

  function sanitizeUrl(input) {
    var trimmed = input.trim();
    if (/^https?:\/\//i.test(trimmed)) return trimmed;
    if (/^[a-zA-Z0-9][-a-zA-Z0-9]*\.[a-zA-Z]{2,}/.test(trimmed)) {
      return 'https://' + trimmed;
    }
    var engine = SEARCH_ENGINES[settings.searchEngine] || SEARCH_ENGINES.google;
    return engine.url + encodeURIComponent(trimmed);
  }

  function showSpeedDial() {
    hideAllPanels();
    currentPanel = 'speedDial';
    dom.speedDial.classList.remove('hidden');
    dom.btnHome.classList.add('active');
    dom.btnBookmarks.classList.remove('active');
    dom.btnHistory.classList.remove('active');
    dom.btnSettings.classList.remove('active');
    dom.btnDownloads.classList.remove('active');
    updateSoftkeys('Bookmarks', 'Go', 'Menu');
  }

  function showBookmarksPanel() {
    hideAllPanels();
    currentPanel = 'bookmarks';
    dom.bookmarksPanel.classList.remove('hidden');
    dom.btnHome.classList.remove('active');
    dom.btnBookmarks.classList.add('active');
    dom.btnHistory.classList.remove('active');
    dom.btnSettings.classList.remove('active');
    dom.btnDownloads.classList.remove('active');
    renderBookmarks();
    updateSoftkeys('Home', 'Open', 'Menu');
  }

  function showHistoryPanel() {
    hideAllPanels();
    currentPanel = 'history';
    dom.historyPanel.classList.remove('hidden');
    dom.btnHome.classList.remove('active');
    dom.btnBookmarks.classList.remove('active');
    dom.btnHistory.classList.add('active');
    dom.btnSettings.classList.remove('active');
    dom.btnDownloads.classList.remove('active');
    renderHistory();
    updateSoftkeys('Home', 'Open', 'Menu');
  }

  function showSettingsPanel() {
    hideAllPanels();
    currentPanel = 'settings';
    dom.settingsPanel.classList.remove('hidden');
    dom.btnHome.classList.remove('active');
    dom.btnBookmarks.classList.remove('active');
    dom.btnHistory.classList.remove('active');
    dom.btnSettings.classList.add('active');
    dom.btnDownloads.classList.remove('active');
    renderSettings();
    updateSoftkeys('Home', 'Toggle', 'Menu');
  }

  // ------------------------------------------------------------------ downloads
  //
  // Downloads are owned by the runtime, not by this app. Anything the browser
  // engine declines to display while you are browsing arrives through the native
  // ContentDelegate and lands in the phone's Downloads folder, so the list here
  // reflects real files a file manager can also see. mozDownloadManager is the
  // KaiOS-facing API over the same service.

  var downloadPoll = 0;

  function downloadManager() {
    return navigator.mozDownloadManager || null;
  }

  function showDownloadsPanel() {
    hideAllPanels();
    currentPanel = 'downloads';
    dom.downloadsPanel.classList.remove('hidden');
    dom.btnHome.classList.remove('active');
    dom.btnBookmarks.classList.remove('active');
    dom.btnHistory.classList.remove('active');
    dom.btnSettings.classList.remove('active');
    dom.btnDownloads.classList.add('active');
    renderDownloads();
    startDownloadPolling();
    updateSoftkeys('Home', 'Open', 'Menu');
  }

  /** Only poll while the panel is visible: a running transfer changes every second. */
  function startDownloadPolling() {
    stopDownloadPolling();
    downloadPoll = setInterval(function () {
      if (currentPanel !== 'downloads') {
        stopDownloadPolling();
        return;
      }
      renderDownloads();
    }, 1000);
  }

  function stopDownloadPolling() {
    if (downloadPoll) {
      clearInterval(downloadPoll);
      downloadPoll = 0;
    }
  }

  function renderDownloads() {
    var manager = downloadManager();
    if (!manager) {
      dom.downloadsList.innerHTML =
        '<div class="empty-state"><p>Downloads need the Kai Runtime host</p></div>';
      return;
    }
    manager.getDownloads().then(function (list) {
      if (!list.length) {
        dom.downloadsList.innerHTML =
          '<div class="empty-state"><p>No downloads yet</p>' +
          '<p class="hint">Files you download while browsing appear here</p></div>';
        return;
      }
      dom.downloadsList.innerHTML = '';
      list.forEach(function (item) {
        dom.downloadsList.appendChild(downloadRow(item));
      });
    }).catch(function () {
      dom.downloadsList.innerHTML =
        '<div class="empty-state"><p>Could not read downloads</p></div>';
    });
  }

  function downloadRow(item) {
    var row = document.createElement('div');
    row.className = 'list-item';

    var title = document.createElement('div');
    title.className = 'list-item-title';
    title.textContent = item.filename;
    row.appendChild(title);

    var sub = document.createElement('div');
    sub.className = 'list-item-url';
    sub.textContent = downloadSummary(item);
    row.appendChild(sub);

    if (item.state === 'downloading') {
      var track = document.createElement('div');
      track.className = 'download-progress';
      var fill = document.createElement('span');
      var pct = item.totalBytes > 0
        ? Math.round((item.currentBytes / item.totalBytes) * 100)
        : 0;
      fill.style.width = (item.totalBytes > 0 ? pct : 100) + '%';
      if (item.totalBytes <= 0) fill.className = 'indeterminate';
      track.appendChild(fill);
      row.appendChild(track);
    }

    row.addEventListener('click', function () {
      if (item.state === 'downloading') {
        downloadManager().cancel(item).then(function () {
          showToast('Download cancelled');
          renderDownloads();
        });
      } else {
        downloadManager().remove(item).then(function () {
          showToast('Removed from list');
          renderDownloads();
        });
      }
    });
    return row;
  }

  function downloadSummary(item) {
    if (item.state === 'downloading') {
      return item.totalBytes > 0
        ? formatBytes(item.currentBytes) + ' of ' + formatBytes(item.totalBytes)
        : formatBytes(item.currentBytes) + ' downloaded';
    }
    if (item.state === 'succeeded') {
      return formatBytes(item.currentBytes) + ' \u00b7 saved to Downloads';
    }
    if (item.state === 'stopped') return 'Cancelled \u00b7 tap to remove';
    return (item.error || 'Failed') + ' \u00b7 tap to remove';
  }

  function formatBytes(count) {
    if (!count || count < 0) return '0 B';
    if (count < 1024) return count + ' B';
    if (count < 1048576) return (count / 1024).toFixed(1) + ' KB';
    if (count < 1073741824) return (count / 1048576).toFixed(1) + ' MB';
    return (count / 1073741824).toFixed(2) + ' GB';
  }

  function showDownloadUrlDialog() {
    dom.dialogTitle.textContent = 'Download a file';
    dom.dialogInput.value = '';
    dom.dialogInput.placeholder = 'https://example.com/file.zip';
    dom.dialogInfo.textContent = 'Saved to the phone\u2019s Downloads folder';
    dom.dialogInfo.classList.remove('hidden');
    dom.dialog.classList.remove('hidden');
    dom.dialog.dataset.action = 'download';
    setTimeout(function () { dom.dialogInput.focus(); }, 50);
  }

  function startDownload(url) {
    var manager = downloadManager();
    if (!manager) {
      showToast('Downloads need the Kai Runtime host');
      return;
    }
    var target = sanitizeUrl(url);
    if (!/^https:/i.test(target)) {
      showToast('Downloads need an https:// address');
      return;
    }
    manager.download(target).then(function (record) {
      showToast('Downloading ' + record.filename);
      showDownloadsPanel();
    }).catch(function (error) {
      showToast((error && error.message) || 'Download failed');
    });
  }

  function hideAllPanels() {
    dom.speedDial.classList.add('hidden');
    dom.bookmarksPanel.classList.add('hidden');
    dom.historyPanel.classList.add('hidden');
    dom.downloadsPanel.classList.add('hidden');
    dom.settingsPanel.classList.add('hidden');
    hideSuggestions();
  }

  function renderSpeedDial() {
    dom.speedDialGrid.innerHTML = '';
    DEFAULT_SPEED_DIAL.forEach(function (site) {
      var el = document.createElement('div');
      el.className = 'speed-dial-item';
      el.innerHTML =
        '<div class="speed-dial-icon" style="background:' + site.color + '">' + site.icon + '</div>' +
        '<div class="speed-dial-label">' + site.label + '</div>';
      el.addEventListener('click', function () { openUrl(site.url); });
      dom.speedDialGrid.appendChild(el);
    });
  }

  function renderBookmarks() {
    dom.bookmarksList.innerHTML = '';
    if (bookmarks.length === 0) {
      dom.bookmarksList.innerHTML = '<div class="empty-state"><svg width="48" height="48" viewBox="0 0 24 24" fill="none" stroke="#666" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><path d="M19 21l-7-5-7 5V5a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2z"></path></svg><p>No bookmarks</p><p class="empty-hint">Bookmark pages for quick access</p></div>';
      return;
    }
    bookmarks.forEach(function (bm, idx) {
      var el = document.createElement('div');
      el.className = 'bm-item';
      el.innerHTML =
        '<div class="bm-icon">' + (bm.title || '?').charAt(0).toUpperCase() + '</div>' +
        '<div class="bm-info">' +
          '<div class="bm-title">' + escapeHtml(bm.title || bm.url) + '</div>' +
          '<div class="bm-url">' + escapeHtml(bm.url) + '</div>' +
        '</div>' +
        '<button class="bm-delete" data-idx="' + idx + '">' +
          '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><line x1="18" y1="6" x2="6" y2="18"></line><line x1="6" y1="6" x2="18" y2="18"></line></svg>' +
        '</button>';
      el.addEventListener('click', function (e) {
        if (e.target.closest('.bm-delete')) return;
        openUrl(bm.url);
      });
      el.querySelector('.bm-delete').addEventListener('click', function (e) {
        e.stopPropagation();
        bookmarks.splice(idx, 1);
        saveData();
        renderBookmarks();
        showToast('Bookmark removed');
      });
      dom.bookmarksList.appendChild(el);
    });
  }

  function showAddBookmarkDialog() {
    dom.dialogTitle.textContent = 'Add Bookmark';
    dom.dialogInput.value = '';
    dom.dialogInput.placeholder = 'https://example.com';
    dom.dialogInput.classList.remove('hidden');
    dom.dialogInfo.classList.add('hidden');
    dom.dialog.dataset.action = 'addBookmark';
    dom.dialog.classList.remove('hidden');
    dom.dialogInput.focus();
  }

  function renderHistory() {
    dom.historyList.innerHTML = '';
    if (history.length === 0) {
      dom.historyList.innerHTML = '<div class="empty-state"><svg width="48" height="48" viewBox="0 0 24 24" fill="none" stroke="#666" stroke-width="1.5" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"></circle><polyline points="12 6 12 12 16 14"></polyline></svg><p>No history</p></div>';
      return;
    }
    var recent = history.slice().reverse();
    recent.forEach(function (item) {
      var el = document.createElement('div');
      el.className = 'hist-item';
      el.innerHTML =
        '<div class="hist-icon">' + (item.title || '?').charAt(0).toUpperCase() + '</div>' +
        '<div class="hist-info">' +
          '<div class="hist-title">' + escapeHtml(item.title || item.url) + '</div>' +
          '<div class="hist-time">' + formatTime(item.time) + '</div>' +
        '</div>';
      el.addEventListener('click', function () { openUrl(item.url); });
      dom.historyList.appendChild(el);
    });
  }

  function addToHistory(url, title) {
    history.push({ url: url, title: title || url, time: Date.now() });
    if (history.length > 500) history = history.slice(-500);
    saveData();
  }

  function renderSettings() {
    dom.settingsList.innerHTML = '';

    var searchEngineNames = Object.keys(SEARCH_ENGINES);
    var currentEngine = SEARCH_ENGINES[settings.searchEngine];

    addSettingItem('Search Engine', currentEngine.name, function () {
      var idx = searchEngineNames.indexOf(settings.searchEngine);
      idx = (idx + 1) % searchEngineNames.length;
      settings.searchEngine = searchEngineNames[idx];
      saveData();
      renderSettings();
      showToast('Search: ' + SEARCH_ENGINES[settings.searchEngine].name);
    });

    addToggleSetting('Data Saver (Opera Turbo)', settings.dataSaver, function (val) {
      settings.dataSaver = val;
      saveData();
    });

    addSettingItem('Proxy Server', settings.proxyServer || 'Not set', function () {
      showProxyServerDialog();
    });

    addToggleSetting('Clear on Exit', settings.clearOnExit, function (val) {
      settings.clearOnExit = val;
      saveData();
    });

    addSettingItem('Clear Browsing Data', '', function () {
      history = [];
      saveData();
      renderHistory();
      showToast('Browsing data cleared');
    });
  }

  function addSettingItem(label, value, onClick) {
    var el = document.createElement('div');
    el.className = 'setting-item';
    el.innerHTML = '<span class="setting-label">' + label + '</span><span class="setting-value">' + value + '</span>';
    el.addEventListener('click', onClick);
    dom.settingsList.appendChild(el);
  }

  function addToggleSetting(label, isOn, onChange) {
    var el = document.createElement('div');
    el.className = 'setting-item';
    el.innerHTML =
      '<span class="setting-label">' + label + '</span>' +
      '<button class="setting-toggle' + (isOn ? ' on' : '') + '"></button>';
    el.querySelector('.setting-toggle').addEventListener('click', function (e) {
      e.stopPropagation();
      var newVal = !this.classList.contains('on');
      this.classList.toggle('on', newVal);
      onChange(newVal);
    });
    dom.settingsList.appendChild(el);
  }

  function showProxyServerDialog() {
    dom.dialogTitle.textContent = 'Proxy Server URL';
    dom.dialogInput.value = settings.proxyServer || '';
    dom.dialogInput.placeholder = 'http://192.168.1.100:3000';
    dom.dialogInput.classList.remove('hidden');
    dom.dialogInfo.classList.add('hidden');
    dom.dialog.dataset.action = 'setProxy';
    dom.dialog.classList.remove('hidden');
    dom.dialogInput.focus();
  }

  function handleDialogConfirm() {
    var action = dom.dialog.dataset.action;
    if (action === 'addBookmark') {
      var url = dom.dialogInput.value.trim();
      if (url) {
        if (!/^https?:\/\//i.test(url)) url = 'https://' + url;
        bookmarks.push({ title: url, url: url, time: Date.now() });
        saveData();
        showToast('Bookmarked');
        renderBookmarks();
      }
    } else if (action === 'download') {
      var target = dom.dialogInput.value.trim();
      if (target) startDownload(target);
    } else if (action === 'setProxy') {
      settings.proxyServer = dom.dialogInput.value.trim();
      saveData();
      showToast('Proxy: ' + (settings.proxyServer || 'disabled'));
      renderSettings();
    }
    hideDialog();
  }

  function hideDialog() {
    dom.dialog.classList.add('hidden');
    dom.dialogInput.classList.remove('hidden');
    dom.dialogInfo.classList.add('hidden');
    dom.dialogInput.value = '';
    dom.dialog.dataset.action = '';
  }

  function showSuggestions(query) {
    if (!query) {
      var suggestions = [];
      history.slice().reverse().slice(0, 5).forEach(function (h) {
        suggestions.push({ type: 'history', title: h.title || h.url, url: h.url });
      });
      bookmarks.slice(0, 3).forEach(function (b) {
        suggestions.push({ type: 'bookmark', title: b.title || b.url, url: b.url });
      });
      if (suggestions.length === 0) { dom.suggestions.classList.add('hidden'); return; }
      renderSuggestions(suggestions);
      return;
    }

    var q = query.toLowerCase();
    var suggestions = [];
    history.forEach(function (h) {
      if (h.url.toLowerCase().indexOf(q) !== -1 || (h.title && h.title.toLowerCase().indexOf(q) !== -1)) {
        suggestions.push({ type: 'history', title: h.title || h.url, url: h.url });
      }
    });
    bookmarks.forEach(function (b) {
      if (b.url.toLowerCase().indexOf(q) !== -1 || (b.title && b.title.toLowerCase().indexOf(q) !== -1)) {
        suggestions.push({ type: 'bookmark', title: b.title || b.url, url: b.url });
      }
    });
    if (query.indexOf('.') !== -1 || query.indexOf('://') !== -1) {
      suggestions.unshift({ type: 'url', title: 'Go to ' + query, url: sanitizeUrl(query) });
    } else if (query.length > 0) {
      var engine = SEARCH_ENGINES[settings.searchEngine] || SEARCH_ENGINES.google;
      suggestions.unshift({ type: 'search', title: 'Search: ' + query, url: engine.url + encodeURIComponent(query) });
    }
    if (suggestions.length === 0) { dom.suggestions.classList.add('hidden'); return; }
    renderSuggestions(suggestions.slice(0, 8));
  }

  function renderSuggestions(items) {
    dom.suggestionsList.innerHTML = '';
    items.forEach(function (item) {
      var el = document.createElement('div');
      el.className = 'suggestion-item';
      var iconSvg = '';
      if (item.type === 'search') {
        iconSvg = '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><circle cx="11" cy="11" r="8"></circle><line x1="21" y1="21" x2="16.65" y2="16.65"></line></svg>';
      } else if (item.type === 'bookmark') {
        iconSvg = '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><path d="M19 21l-7-5-7 5V5a2 2 0 0 1 2-2h10a2 2 0 0 1 2 2z"></path></svg>';
      } else if (item.type === 'history') {
        iconSvg = '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"></circle><polyline points="12 6 12 12 16 14"></polyline></svg>';
      } else {
        iconSvg = '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.5" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="10"></circle><line x1="2" y1="12" x2="22" y2="12"></line><path d="M12 2a15.3 15.3 0 0 1 4 10 15.3 15.3 0 0 1-4 10 15.3 15.3 0 0 1-4-10 15.3 15.3 0 0 1 4-10z"></path></svg>';
      }
      el.innerHTML =
        '<span class="sug-icon">' + iconSvg + '</span>' +
        '<div class="sug-text">' +
          '<div>' + escapeHtml(item.title) + '</div>' +
          '<div class="sug-url">' + escapeHtml(item.url) + '</div>' +
        '</div>';
      el.addEventListener('click', function () { openUrl(item.url); });
      dom.suggestionsList.appendChild(el);
    });
    dom.suggestions.classList.remove('hidden');
  }

  function hideSuggestions() {
    dom.suggestions.classList.add('hidden');
  }

  function showContextMenu() {
    dom.contextMenu.classList.remove('hidden');
  }

  function hideContextMenu() {
    dom.contextMenu.classList.add('hidden');
  }

  function updateSoftkeys(left, center, right) {
    // KaiOS provides its own system softkey bar; no app-rendered softkeys needed
  }

  function showToast(message) {
    dom.toast.textContent = message;
    dom.toast.classList.remove('hidden', 'toast-out');
    clearTimeout(dom.toast._timeout);
    dom.toast._timeout = setTimeout(function () {
      dom.toast.classList.add('toast-out');
      setTimeout(function () { dom.toast.classList.add('hidden'); }, 300);
    }, 2000);
  }

  function formatTime(ts) {
    var d = new Date(ts);
    var now = new Date();
    var diff = now - d;
    if (diff < 60000) return 'Just now';
    if (diff < 3600000) return Math.floor(diff / 60000) + 'm ago';
    if (diff < 86400000) return Math.floor(diff / 3600000) + 'h ago';
    var month = (d.getMonth() + 1).toString().padStart(2, '0');
    var day = d.getDate().toString().padStart(2, '0');
    return month + '/' + day;
  }

  function escapeHtml(str) {
    var div = document.createElement('div');
    div.textContent = str || '';
    return div.innerHTML;
  }

  init();
})();
