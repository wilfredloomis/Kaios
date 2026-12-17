(function () {
  "use strict";

  var YOUTUBE = "https://m.youtube.com/";
  var SEARCH = YOUTUBE + "results?search_query=";
  var RECENT_KEY = "kai-youtube-recent";
  var query = document.getElementById("query");
  var main = document.getElementById("main");
  var network = document.getElementById("network");
  var networkLabel = network.querySelector("span");
  var recentSection = document.getElementById("recent-section");
  var recentList = document.getElementById("recent");
  var toast = document.getElementById("toast");
  var toastTimer = 0;
  var recentSearches = loadRecent();

  function loadRecent() {
    try {
      var stored = JSON.parse(localStorage.getItem(RECENT_KEY));
      return Array.isArray(stored) ? stored.filter(function (item) {
        return typeof item === "string" && item.trim();
      }).slice(0, 6) : [];
    } catch (_) {
      return [];
    }
  }

  function saveRecent(value) {
    recentSearches = recentSearches.filter(function (item) {
      return item.toLowerCase() !== value.toLowerCase();
    });
    recentSearches.unshift(value);
    recentSearches = recentSearches.slice(0, 6);
    localStorage.setItem(RECENT_KEY, JSON.stringify(recentSearches));
    renderRecent();
  }

  function renderRecent() {
    recentList.textContent = "";
    recentSection.hidden = recentSearches.length === 0;
    recentSearches.forEach(function (value) {
      var button = document.createElement("button");
      var label = document.createElement("span");
      label.textContent = value;
      button.type = "button";
      button.setAttribute("data-search", value);
      button.appendChild(label);
      recentList.appendChild(button);
    });
  }

  function notify(message) {
    clearTimeout(toastTimer);
    toast.textContent = message;
    toast.hidden = false;
    toastTimer = setTimeout(function () { toast.hidden = true; }, 2200);
  }

  function updateNetwork() {
    var online = navigator.onLine !== false;
    network.className = online ? "network" : "network offline";
    networkLabel.textContent = online ? "ONLINE" : "OFFLINE";
  }

  function openUrl(url) {
    if (navigator.onLine === false) {
      notify("You are offline");
      return;
    }
    window.location.assign(url);
  }

  function search(value) {
    var text = String(value || "").trim();
    if (!text) {
      query.focus();
      notify("Enter a search");
      return;
    }
    saveRecent(text);
    openUrl(SEARCH + encodeURIComponent(text));
  }

  function moveFocus(direction) {
    var controls = Array.prototype.slice.call(document.querySelectorAll("button, input"))
      .filter(function (control) { return !control.disabled && control.offsetParent !== null; });
    if (!controls.length) return;
    var index = controls.indexOf(document.activeElement);
    index = index < 0 ? 0 : (index + direction + controls.length) % controls.length;
    controls[index].focus();
    controls[index].scrollIntoView({ block: "nearest", behavior: "smooth" });
  }

  document.getElementById("search-form").addEventListener("submit", function (event) {
    event.preventDefault();
    search(query.value);
  });

  document.addEventListener("click", function (event) {
    var urlButton = event.target.closest("[data-url]");
    var searchButton = event.target.closest("[data-search]");
    if (urlButton) openUrl(urlButton.getAttribute("data-url"));
    else if (searchButton) search(searchButton.getAttribute("data-search"));
  });

  document.getElementById("clear-recent").addEventListener("click", function () {
    recentSearches = [];
    localStorage.removeItem(RECENT_KEY);
    renderRecent();
    notify("Recent searches cleared");
  });

  document.addEventListener("keydown", function (event) {
    var typing = document.activeElement === query;
    if (event.key === "SoftLeft") {
      event.preventDefault();
      if (typing) query.blur();
      else window.history.back();
    } else if (event.key === "SoftRight") {
      event.preventDefault();
      openUrl(YOUTUBE);
    } else if (event.key === "*") {
      event.preventDefault();
      query.focus();
      query.select();
    } else if (event.key === "#" && !typing) {
      event.preventDefault();
      openUrl(YOUTUBE);
    } else if (event.key === "0" && !typing) {
      event.preventDefault();
      main.scrollTo({ top: 0, behavior: "smooth" });
    } else if (!typing && (event.key === "ArrowDown" || event.key === "ArrowRight")) {
      event.preventDefault();
      moveFocus(1);
    } else if (!typing && (event.key === "ArrowUp" || event.key === "ArrowLeft")) {
      event.preventDefault();
      moveFocus(-1);
    } else if (event.key === "Enter" && document.activeElement && document.activeElement.tagName === "BUTTON") {
      event.preventDefault();
      document.activeElement.click();
    } else if (event.key === "EndCall") {
      event.preventDefault();
      window.close();
    }
  });

  window.addEventListener("online", updateNetwork);
  window.addEventListener("offline", updateNetwork);
  updateNetwork();
  renderRecent();
})();
