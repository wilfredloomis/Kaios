package com.kaios.runner.compatibility

import android.content.Context
import com.kaios.runner.services.EmulatorClock

class ShimProvider(private val context: Context) {

    fun getShimScript(profile: CompatibilityProfile): String {
        // The shim is deterministic for a given profile but is fairly large to
        // assemble. Building it fresh on every app launch added avoidable work
        // to the critical path, so cache the result. The key carries the screen
        // dimensions as well as the id, because per-app legacy viewport detection
        // hands out profiles that share an id but differ in size.
        val clockOffset = EmulatorClock(context).offsetMillis()
        val key = "${profile.id}:${profile.screenWidth}x${profile.screenHeight}:$clockOffset"
        cache[key]?.let { return it }
        val script = buildString {
            appendLine(getViewportShim(profile))
            appendLine(getBaseShim())
            appendLine(getSimulationShim(clockOffset))
            appendLine(getSoftKeyShim(profile))
            appendLine(getDeviceApiShim(profile))
            appendLine(getLegacyPlatformShim())
            appendLine(getKaiOsPlatformShim(profile))
            appendLine(getKaiOsApiShim(profile))
        }
        cache[key] = script
        return script
    }

    /**
     * KaiOS apps are authored for a fixed small screen (e.g. 240x320 on 2.x). On a modern tall
     * Android display they render into the wrong region / at the wrong scale, which is why the
     * game canvas appears cropped or misplaced. Inject a viewport meta targeting the profile
     * width so the page lays out at its intended resolution and scales to fill the GeckoView.
     */
    private fun getViewportShim(profile: CompatibilityProfile): String = """
(function() {
    if (window.__kaiosViewportShimLoaded) return;
    window.__kaiosViewportShimLoaded = true;
    var TARGET_WIDTH = ${profile.screenWidth};
    var TARGET_HEIGHT = ${profile.screenHeight};

    function ensureViewport() {
        try {
            var head = document.head || document.getElementsByTagName('head')[0];
            if (!head) return;
            var meta = document.querySelector('meta[name="viewport"]');
            if (!meta) {
                meta = document.createElement('meta');
                meta.setAttribute('name', 'viewport');
                head.insertBefore(meta, head.firstChild);
            }
            // Lock layout to the app's intended width; the browser scales it to fit the display.
            meta.setAttribute('content', 'width=' + TARGET_WIDTH + ', initial-scale=' +
                (window.innerWidth ? (window.innerWidth / TARGET_WIDTH) : 1) +
                ', user-scalable=no');
        } catch (_) {}
    }

    // Legacy apps size themselves off window.screen rather than the viewport, so the
    // facade has to report the same fixed stage the viewport meta locks the layout to.
    // Without this a 320x240 game reads a 1080x2400 screen and scales itself off-canvas.
    (function() {
        var overrides = {
            width: TARGET_WIDTH,
            height: TARGET_HEIGHT,
            availWidth: TARGET_WIDTH,
            availHeight: TARGET_HEIGHT,
            colorDepth: 24,
            pixelDepth: 24
        };
        Object.keys(overrides).forEach(function(name) {
            try {
                Object.defineProperty(window.screen, name, {
                    configurable: true,
                    get: function() { return overrides[name]; }
                });
            } catch (_) {}
        });
        var orientationType = TARGET_WIDTH > TARGET_HEIGHT ? 'landscape-primary' : 'portrait-primary';
        try {
            Object.defineProperty(window.screen, 'mozOrientation', {
                configurable: true,
                get: function() { return orientationType; }
            });
        } catch (_) {}
        if (window.screen.orientation) {
            try {
                Object.defineProperty(window.screen.orientation, 'type', {
                    configurable: true,
                    get: function() { return orientationType; }
                });
            } catch (_) {}
        }
    })();

    if (document.head) {
        ensureViewport();
    } else {
        document.addEventListener('DOMContentLoaded', ensureViewport);
        // Also try as soon as head is parsed.
        var attempts = 0;
        var poll = setInterval(function() {
            attempts++;
            if (document.head) { ensureViewport(); clearInterval(poll); }
            else if (attempts > 50) { clearInterval(poll); }
        }, 10);
    }
})();
""".trimIndent()

    private fun getBaseShim(): String = """
(function() {
    if (window.__kaiosShimLoaded) return;
    window.__kaiosShimLoaded = true;

    window.KaiOSHost = {
        _pending: {},
        _id: 0,
        request: function(method, params) {
            return new Promise(function(resolve, reject) {
                var id = ++KaiOSHost._id;
                KaiOSHost._pending[id] = { resolve: resolve, reject: reject };
                try {
                    var msg = JSON.stringify({ method: method, parameters: params || {} });
                    window.__kaiosBridgeMessage(id, msg);
                } catch(e) {
                    delete KaiOSHost._pending[id];
                    reject(e);
                }
            });
        },
        _handleResponse: function(id, success, data, error) {
            var p = KaiOSHost._pending[id];
            if (!p) return;
            delete KaiOSHost._pending[id];
            if (success) p.resolve(data);
            else p.reject(new Error(error || 'Unknown error'));
        }
    };

    // Delivers a host-bridge request to native code. The request is POSTed to the loopback
    // server's bridge endpoint, and the JSON response is routed back to the pending promise.
    window.__kaiosBridgeNativeSend = function(id, msg) {
        fetch('/__kaios_bridge', {
            method: 'POST',
            cache: 'no-store',
            headers: { 'Content-Type': 'application/json' },
            body: msg
        }).then(function(response) {
            return response.json();
        }).then(function(r) {
            window.KaiOSHost._handleResponse(id, r.success, r.data, r.error);
        }).catch(function(e) {
            window.KaiOSHost._handleResponse(id, false, null, (e && e.message) || 'Bridge request failed');
        });
    };

    window.__kaiosBridgeMessage = function(id, msg) {
        window.__kaiosBridgeNativeSend(id, msg);
    };

    window.__kaiosBridgeResponse = function(id, json) {
        try {
            var r = JSON.parse(json);
            window.KaiOSHost._handleResponse(id, r.success, r.data, r.error);
        } catch(e) {}
    };
})();
""".trimIndent()

    private fun getSimulationShim(clockOffset: Long): String = """
(function() {
    if (window.__kaiosSimulation) return;

    var NativeDate = window.Date;
    var baseTime = NativeDate.now() + ${clockOffset};
    var baseElapsed = window.performance && typeof performance.now === 'function'
        ? performance.now() : 0;

    function elapsedNow() {
        return window.performance && typeof performance.now === 'function'
            ? performance.now() : 0;
    }

    function simulatedNow() {
        return baseTime + (elapsedNow() - baseElapsed);
    }

    function SimulatedDate() {
        var args = Array.prototype.slice.call(arguments);
        if (!(this instanceof SimulatedDate)) {
            return new NativeDate(simulatedNow()).toString();
        }
        if (!args.length) return new NativeDate(simulatedNow());
        return new (Function.prototype.bind.apply(NativeDate, [null].concat(args)))();
    }

    SimulatedDate.prototype = NativeDate.prototype;
    try { Object.setPrototypeOf(SimulatedDate, NativeDate); } catch (_) {}
    SimulatedDate.now = simulatedNow;
    SimulatedDate.parse = NativeDate.parse;
    SimulatedDate.UTC = NativeDate.UTC;
    window.Date = SimulatedDate;

    function setTime(value) {
        var next = value instanceof NativeDate ? value.getTime() : Number(value);
        if (!isFinite(next)) throw new TypeError('Invalid time');
        baseTime = next;
        baseElapsed = elapsedNow();
        if (window.KaiOSHost && typeof window.KaiOSHost.request === 'function') {
            window.KaiOSHost.request('setEmulatorTime', { epochMillis: next }).catch(function() {});
        }
    }

    function eventTarget(target) {
        var listeners = {};
        target.addEventListener = function(type, callback) {
            if (typeof callback !== 'function') return;
            if (!listeners[type]) listeners[type] = [];
            if (listeners[type].indexOf(callback) < 0) listeners[type].push(callback);
        };
        target.removeEventListener = function(type, callback) {
            var list = listeners[type];
            if (!list) return;
            var index = list.indexOf(callback);
            if (index >= 0) list.splice(index, 1);
        };
        target.dispatchEvent = function(event) {
            var list = (listeners[event.type] || []).slice();
            list.forEach(function(callback) { callback.call(target, event); });
            var handler = target['on' + event.type];
            if (typeof handler === 'function') handler.call(target, event);
            return true;
        };
        return target;
    }

    function domRequest(result, error) {
        var request = { result: null, error: null, onsuccess: null, onerror: null };
        setTimeout(function() {
            request.result = result;
            request.error = error || null;
            var callback = error ? request.onerror : request.onsuccess;
            if (typeof callback === 'function') callback.call(request, { target: request });
        }, 0);
        return request;
    }

    var wifiNetwork = {
        ssid: 'KaiOS Runner',
        security: ['WPA2-PSK'],
        known: true,
        connected: true
    };
    var connection = eventTarget({
        type: 'wifi',
        effectiveType: '4g',
        downlink: 10,
        rtt: 50,
        saveData: false,
        onchange: null
    });
    var wifiManager = eventTarget({
        enabled: true,
        macAddress: '02:00:00:00:00:01',
        connection: { status: 'connected', network: wifiNetwork },
        connectionInformation: {
            signalStrength: -45,
            relSignalStrength: 85,
            ipAddress: '192.168.1.2',
            linkSpeed: 72
        },
        getNetworks: function() { return domRequest([wifiNetwork], null); },
        getKnownNetworks: function() { return domRequest([wifiNetwork], null); },
        associate: function() { return domRequest(wifiNetwork, null); },
        forget: function() { return domRequest(null, null); },
        wpsConnect: function() { return domRequest(wifiNetwork, null); },
        setPowerSavingMode: function() {},
        onenabled: null,
        ondisabled: null,
        onstatuschange: null,
        onconnectioninfoupdate: null
    });
    var online = true;

    function defineNavigator(name, descriptor) {
        try {
            Object.defineProperty(navigator, name, Object.assign({
                configurable: true,
                enumerable: true
            }, descriptor));
        } catch (_) {
            if ('value' in descriptor) {
                try { navigator[name] = descriptor.value; } catch (__) {}
            }
        }
    }

    defineNavigator('onLine', { get: function() { return online; } });
    defineNavigator('connection', { value: connection });
    defineNavigator('mozConnection', { value: connection });
    defineNavigator('mozWifiManager', { value: wifiManager });
    defineNavigator('mozTimeManager', {
        value: { set: function(time) { setTime(time); return domRequest(null, null); } }
    });

    window.__kaiosSimulation = {
        now: simulatedNow,
        setTime: setTime,
        setNetwork: function(type, connected) {
            var wasOnline = online;
            online = connected !== false;
            connection.type = online ? (type || 'wifi') : 'none';
            wifiManager.enabled = online && connection.type === 'wifi';
            wifiManager.connection.status = wifiManager.enabled ? 'connected' : 'disconnected';
            wifiManager.connection.network = wifiManager.enabled ? wifiNetwork : null;
            connection.dispatchEvent(new Event('change'));
            wifiManager.dispatchEvent(new Event('statuschange'));
            if (online !== wasOnline) window.dispatchEvent(new Event(online ? 'online' : 'offline'));
        },
        connection: connection,
        wifiManager: wifiManager
    };
})();
""".trimIndent()

    private fun getSoftKeyShim(profile: CompatibilityProfile): String {
        if (profile.keyboardMode.name == "TOUCH") return ""
        return """
(function() {
    document.addEventListener('keydown', function(e) {
        if (e.key === 'SoftLeft') {
            var ev = new CustomEvent('softleft', { detail: {} });
            document.dispatchEvent(ev);
        }
        if (e.key === 'SoftRight') {
            var ev = new CustomEvent('softright', { detail: {} });
            document.dispatchEvent(ev);
        }
    });
})();
""".trimIndent()
    }

    private fun getDeviceApiShim(profile: CompatibilityProfile): String {
        val apis = mutableListOf<String>()

        apis.add("""
if (!navigator.vibrate) {
    navigator.vibrate = function(duration) {
        return KaiOSHost.request('vibrate', { duration: typeof duration === 'number' ? duration : 200 });
    };
}
""".trimIndent())

        if ("battery" in profile.availableApis) {
            apis.add("""
if (!navigator.getBattery) {
    navigator.getBattery = function() {
        return KaiOSHost.request('getBattery').then(function(data) {
            var result = {
                level: data.level,
                charging: data.charging,
                chargingTime: data.chargingTime != null ? data.chargingTime : 0,
                dischargingTime: data.dischargingTime != null ? data.dischargingTime : Infinity,
                addEventListener: function() {},
                removeEventListener: function() {}
            };
            // Set legacy navigator.battery once we have data
            try { navigator.battery = result; } catch (_) {}
            return result;
        });
    };
    // Seed navigator.battery lazily at first opportunity
    if (window.KaiOSHost && typeof window.KaiOSHost.request === 'function') {
        (function() {
            var req = navigator.getBattery();
            req.then(function(b) { try { navigator.battery = b; } catch (_) {} });
        })();
    }
}
""".trimIndent())
        }

        if ("geolocation" in profile.availableApis) {
            // Route geolocation through the host bridge so the debug fake-GPS override applies
            // and KaiOS apps get a consistent position source.
            apis.add("""
(function() {
    function toPosition(data) {
        return {
            coords: {
                latitude: data.latitude,
                longitude: data.longitude,
                accuracy: data.accuracy || 50,
                altitude: data.altitude != null ? data.altitude : null,
                altitudeAccuracy: null,
                heading: data.heading != null ? data.heading : null,
                speed: data.speed != null ? data.speed : null
            },
            timestamp: Date.now()
        };
    }
    var _watchId = 0;
    var _watches = {};
    var hostGeolocation = {
        getCurrentPosition: function(success, error, options) {
            KaiOSHost.request('getGeolocation').then(function(data) {
                if (typeof success === 'function') success(toPosition(data));
            }).catch(function(err) {
                if (typeof error === 'function') error({ code: 2, message: err.message });
            });
        },
        watchPosition: function(success, error, options) {
            var id = ++_watchId;
            // Deliver first position immediately
            this.getCurrentPosition(success, error, options);
            // Then poll every 5 seconds (or as specified by maximumAge)
            var interval = (options && options.maximumAge) ? Math.max(options.maximumAge, 2000) : 5000;
            _watches[id] = setInterval(function() {
                KaiOSHost.request('getGeolocation').then(function(data) {
                    if (typeof success === 'function') success(toPosition(data));
                }).catch(function(err) {
                    if (typeof error === 'function') error({ code: 2, message: err.message });
                });
            }, interval);
            return id;
        },
        clearWatch: function(id) {
            if (_watches[id]) {
                clearInterval(_watches[id]);
                delete _watches[id];
            }
        }
    };
    try {
        Object.defineProperty(navigator, 'geolocation', {
            configurable: true,
            enumerable: true,
            get: function() { return hostGeolocation; }
        });
    } catch (_) {
        navigator.geolocation = hostGeolocation;
    }
})();
""".trimIndent())
        }

        if ("contacts" in profile.availableApis) {
            apis.add("""
if (!navigator.mozContacts) {
    navigator.mozContacts = {
        getAll: function() {
            return KaiOSHost.request('getContacts').then(function(data) {
                return data.contacts || [];
            });
        },
        add: function(contact) {
            return KaiOSHost.request('addContact', { contact: contact });
        }
    };
}
""".trimIndent())
        }

        apis.add("""
if (!window.Notification) {
    window.Notification = function(title, options) {
        KaiOSHost.request('sendNotification', {
            title: title,
            body: (options && options.body) || ''
        });
    };
    window.Notification.permission = 'granted';
    window.Notification.requestPermission = function() { return Promise.resolve('granted'); };
}
""".trimIndent())

        // Audio capture polyfill — allows KaiOS apps to record audio via
        // navigator.audioCapture or MozActivity record with type audio/*
        if ("audio-capture" in profile.availableApis) {
            apis.add("""
(function() {
    if (window.audioCapture) return;

    // Simple in-memory recorder state tracking
    var _recording = false;
    var _sessionId = null;

    window.audioCapture = {
        /**
         * Starts recording audio from the device microphone.
         * @param {Object} [options]
         * @param {number} [options.maxDurationSec=300]  Max recording length
         * @param {string} [options.quality="high"]       "low" or "high"
         * @returns {Promise<{sessionId, filename, filePath, mimeType}>}
         */
        start: function(options) {
            if (_recording) {
                return Promise.resolve({ success: false, error: 'Already recording', sessionId: _sessionId });
            }
            return KaiOSHost.request('startAudioCapture', options || {}).then(function(data) {
                if (data.success) {
                    _recording = true;
                    _sessionId = data.sessionId;
                }
                return data;
            });
        },

        /**
         * Stops the current recording and returns the captured file metadata.
         * @returns {Promise<{sessionId, filename, filePath, durationMs, fileSizeBytes, mimeType}>}
         */
        stop: function() {
            if (!_recording) {
                return Promise.resolve({ success: false, error: 'No recording in progress' });
            }
            return KaiOSHost.request('stopAudioCapture').then(function(data) {
                _recording = false;
                _sessionId = null;
                return data;
            });
        },

        /**
         * Returns the current recording status.
         * @returns {Promise<{recording, sessionId, elapsedMs}>}
         */
        getStatus: function() {
            return KaiOSHost.request('getAudioCaptureStatus').then(function(data) {
                return data;
            });
        },

        /**
         * Returns true while recording is in progress.
         */
        get isRecording() { return _recording; },
        get sessionId() { return _sessionId; }
    };

    // Wire MozActivity record to real audio capture
    var _origMozActivity = window.MozActivity;
    window.MozActivity = function(options) {
        if (options && (options.name === 'record' || options.name === 'pick') &&
            options.data && options.data.type &&
            (options.data.type.indexOf('audio') >= 0 || options.data.type === 'audio/*')) {
            var self = this;
            self.readyState = 'pending';
            self.result = null;
            self.error = null;
            self.onsuccess = null;
            self.onerror = null;
            self.then = function(cb) { if (typeof cb === 'function') setTimeout(function() { cb(self.result); }, 0); return self; };
            self.catch = function(cb) { return self; };

            if (options.data.type.indexOf('audio') >= 0) {
                // Audio record workflow: start, show UI, stop
                window.audioCapture.start({ maxDurationSec: 60, quality: 'high' }).then(function(startData) {
                    if (startData.success) {
                        // After a short recording period (simulating user pressing stop)
                        // In a real app the UI would let the user control this.
                        // For now we record for 5 seconds then stop.
                        setTimeout(function() {
                            window.audioCapture.stop().then(function(stopData) {
                                self.readyState = 'done';
                                self.result = {
                                    blob: null,
                                    url: stopData.filePath || '',
                                    filename: stopData.filename || 'recording.m4a',
                                    type: stopData.mimeType || 'audio/mp4',
                                    size: stopData.fileSizeBytes || 0
                                };
                                if (typeof self.onsuccess === 'function') self.onsuccess.call(self, { target: self });
                            });
                        }, 5000);
                    } else {
                        self.readyState = 'done';
                        self.error = startData.error || 'Recording failed';
                        if (typeof self.onerror === 'function') self.onerror.call(self, { target: self });
                    }
                });
            }
            return;
        }
        if (typeof _origMozActivity === 'function') {
            return new _origMozActivity(options);
        }
    };
    if (_origMozActivity) { try { Object.setPrototypeOf(window.MozActivity, _origMozActivity); } catch (_) {} }
})();
""".trimIndent())
        }

        //        Mobile connection polyfill — allows KaiOS apps to read SIM & network
        // info via navigator.mozMobileConnection (and dual-SIM via .mozMobileConnections)
        if ("telephony" in profile.availableApis) {
            apis.add("""
(function() {
    if (navigator.mozMobileConnection) return;

    var _listeners = { voicechange: [], datachange: [], iccinfochange: [] };
    var _pollInterval = null;

    function hasListeners() {
        return _listeners.voicechange.length > 0 ||
               _listeners.datachange.length > 0 ||
               _listeners.iccinfochange.length > 0;
    }
    function startPolling() {
        if (_pollInterval !== null) return;
        setTimeout(refreshConnection, 100);
        _pollInterval = setInterval(refreshConnection, 30000);
    }
    function stopPolling() {
        if (_pollInterval !== null) { clearInterval(_pollInterval); _pollInterval = null; }
    }
    function addEventListener(type, cb) {
        if (_listeners[type] && typeof cb === 'function') {
            _listeners[type].push(cb);
            startPolling();
        }
    }
    function removeEventListener(type, cb) {
        if (_listeners[type] && typeof cb === 'function') {
            _listeners[type] = _listeners[type].filter(function(f) { return f !== cb; });
            if (!hasListeners()) stopPolling();
        }
    }
    function dispatch(type, data) {
        (_listeners[type] || []).slice().forEach(function(cb) { try { cb(data); } catch (_) {} });
        var handler = connection['on' + type];
        if (typeof handler === 'function') try { handler(data); } catch (_) {}
    }

    // Build a connection object from bridge data
    function buildConnection(bridgeData) {
        var voice = bridgeData.voice || {};
        var data = bridgeData.data || {};
        return {
            voice: {
                connected: voice.connected || false,
                emergencyCallsOnly: voice.emergencyCallsOnly || false,
                roaming: voice.roaming || false,
                network: voice.network || null,
                type: voice.type || 'none',
                state: voice.state || 'notSearching',
                signalStrength: voice.signalStrength || null,
                relSignalStrength: voice.relSignalStrength || 0
            },
            data: {
                connected: data.connected || false,
                roaming: data.roaming || false,
                network: data.network || null,
                type: data.type || 'none',
                state: data.state || 'notSearching',
                signalStrength: data.signalStrength || null,
                relSignalStrength: data.relSignalStrength || 0
            },
            iccId: bridgeData.iccId || '',
            iccInfo: bridgeData.iccInfo || { mcc: '', mnc: '', spn: '', iccid: '' },
            radioTech: bridgeData.radioTech || 'none',
            addEventListener: addEventListener,
            removeEventListener: removeEventListener,
            onvoicechange: null,
            ondatachange: null,
            oniccinfochange: null
        };
    }

    var connection = buildConnection({});

    // Poll every 30 seconds for updated state
    function refreshConnection() {
        if (window.KaiOSHost && typeof window.KaiOSHost.request === 'function') {
            KaiOSHost.request('getMobileConnectionInfo').then(function(data) {
                var prev = connection;
                connection = buildConnection(data || {});
                connection.addEventListener = addEventListener;
                connection.removeEventListener = removeEventListener;

                // If voice state changed, fire event
                if (JSON.stringify(prev.voice) !== JSON.stringify(connection.voice)) {
                    dispatch('voicechange', { connection: connection });
                }
                if (JSON.stringify(prev.data) !== JSON.stringify(connection.data)) {
                    dispatch('datachange', { connection: connection });
                }
                if (prev.iccId !== connection.iccId) {
                    dispatch('iccinfochange', { connection: connection });
                }
            }).catch(function() {
                // Silently ignore — no permission or no SIM
            });
        }
    }

    // Polling starts only when the first event listener is attached (see addEventListener
    // above) and stops when the last listener is removed, avoiding idle bridge calls.

    try {
        Object.defineProperty(navigator, 'mozMobileConnection', {
            configurable: true,
            enumerable: true,
            get: function() { return connection; }
        });
    } catch (_) {
        navigator.mozMobileConnection = connection;
    }

    // Dual-SIM support via mozMobileConnections array
    try {
        Object.defineProperty(navigator, 'mozMobileConnections', {
            configurable: true,
            enumerable: true,
            get: function() { return [connection]; }
        });
    } catch (_) {
        navigator.mozMobileConnections = [connection];
    }
})();
""".trimIndent())
        }

        // Camera polyfill — allows KaiOS apps to capture photos via navigator.camera
        // or via MozActivity pick with type image/*
        if ("camera" in profile.availableApis) {
            apis.add("""
(function() {
    if (navigator.camera) return;
    navigator.camera = {
        takePicture: function(options) {
            return KaiOSHost.request('takePhoto').then(function(data) {
                return { path: data.path, filename: data.filename };
            });
        },
        getCamera: function() {
            return Promise.resolve({ id: 'back', type: 'back' });
        }
    };
    // Wire MozActivity image pick to real camera
    var _origMozActivity = window.MozActivity;
    window.MozActivity = function(options) {
        if (options && (options.name === 'pick' || options.name === 'record') &&
            options.data && options.data.type && options.data.type.indexOf('image') >= 0) {
            var self = this;
            self.readyState = 'pending';
            self.result = null;
            self.error = null;
            self.onsuccess = null;
            self.onerror = null;
            self.then = function(cb) { if (typeof cb === 'function') setTimeout(function() { cb(self.result); }, 0); return self; };
            self.catch = function(cb) { return self; };
            KaiOSHost.request('takePhoto').then(function(data) {
                self.readyState = 'done';
                self.result = { blob: null, url: data.path, filename: data.filename };
                if (typeof self.onsuccess === 'function') self.onsuccess.call(self, { target: self });
            }).catch(function(err) {
                self.readyState = 'done';
                self.error = err;
                if (typeof self.onerror === 'function') self.onerror.call(self, { target: self });
            });
            return;
        }
        if (typeof _origMozActivity === 'function') {
            return new _origMozActivity(options);
        }
    };    if (_origMozActivity) { try { Object.setPrototypeOf(window.MozActivity, _origMozActivity); } catch (_) {} }})();
""".trimIndent())
        }

        // Bluetooth polyfill — allows KaiOS apps to access device Bluetooth
        // via navigator.mozBluetooth.getDefaultAdapter() with real bridge-backed operations
        if ("bluetooth" in profile.availableApis) {
            apis.add("""
(function() {
    if (navigator.mozBluetooth && navigator.mozBluetooth.__bridgeBacked) return;

    function promiseRequest(promise) {
        var req = { result: null, error: null, onsuccess: null, onerror: null };
        promise.then(function(r) {
            req.result = r;
            if (typeof req.onsuccess === 'function') req.onsuccess.call(req, { target: req });
        }).catch(function(e) {
            req.error = e;
            if (typeof req.onerror === 'function') req.onerror.call(req, { target: req });
        });
        return req;
    }

    function buildAdapter(data) {
        var listeners = {};
        return {
            address: data.address || '',
            name: data.name || 'Android Device',
            discoverable: !!data.discoverable,
            discovering: !!data.discovering,
            state: data.state || 'disabled',
            addEventListener: function(type, cb) {
                if (typeof cb !== 'function') return;
                (listeners[type] || (listeners[type] = [])).push(cb);
            },
            removeEventListener: function(type, cb) {
                var arr = listeners[type];
                if (!arr) return;
                var i = arr.indexOf(cb);
                if (i !== -1) arr.splice(i, 1);
            },
            onattributechanged: null,
            ondevicefound: null,
            onpairedstatuschanged: null,

            startDiscovery: function() {
                return promiseRequest(
                    KaiOSHost.request('bluetoothStartDiscovery').then(function() {
                        return null;
                    })
                );
            },
            stopDiscovery: function() {
                return promiseRequest(
                    KaiOSHost.request('bluetoothStopDiscovery').then(function() {
                        return null;
                    })
                );
            },
            pair: function(address) {
                return promiseRequest(
                    KaiOSHost.request('bluetoothPair', { address: address }).then(function() {
                        return null;
                    })
                );
            },
            unpair: function(address) {
                return promiseRequest(
                    KaiOSHost.request('bluetoothUnpair', { address: address }).then(function() {
                        return null;
                    })
                );
            },
            setDiscoverable: function(timeout) {
                return promiseRequest(Promise.resolve(null));
            },
            sendFile: function(macAddress, blob, mimeType) {
                return promiseRequest(Promise.reject({ name: 'NotSupportedError' }));
            },
            getPairedDevices: function() {
                return promiseRequest(
                    KaiOSHost.request('getBluetoothBondedDevices').then(function(data) {
                        return data.devices || [];
                    })
                );
            }
        };
    }

    // Fetch adapter info and build the mozBluetooth object
    var bluetooth = {
        __bridgeBacked: true,
        enabled: false,
        _adapter: null,
        addEventListener: function(type, cb) {
            if (typeof cb !== 'function') return;
            (listeners[type] || (listeners[type] = [])).push(cb);
        },
        removeEventListener: function(type, cb) {
            var arr = listeners[type];
            if (!arr) return;
            var i = arr.indexOf(cb);
            if (i !== -1) arr.splice(i, 1);
        },
        onattributechanged: null,
        onadapteradded: null,
        getDefaultAdapter: function() {
            if (bluetooth._adapter) {
                return promiseRequest(Promise.resolve(bluetooth._adapter));
            }
            return promiseRequest(
                KaiOSHost.request('getBluetoothInfo').then(function(data) {
                    bluetooth.enabled = !!data.enabled;
                    bluetooth._adapter = buildAdapter(data);
                    return bluetooth._adapter;
                })
            );
        },
        getAdapters: function() {
            return bluetooth.getDefaultAdapter().then(function(adapter) {
                return [adapter];
            });
        }
    };
    var listeners = {};

    // Initial fetch
    KaiOSHost.request('getBluetoothInfo').then(function(data) {
        bluetooth.enabled = !!data.enabled;
        if (data.available && data.enabled) {
            bluetooth._adapter = buildAdapter(data);
        }
    }).catch(function() {});

    try {
        Object.defineProperty(navigator, 'mozBluetooth', {
            configurable: true,
            enumerable: true,
            get: function() { return bluetooth; }
        });
    } catch (_) {
        navigator.mozBluetooth = bluetooth;
    }
})();
""".trimIndent())
        }

        // NFC polyfill — allows KaiOS apps to access NFC hardware
        // via navigator.mozNfc with real bridge-backed info
        if ("nfc" in profile.availableApis) {
            apis.add("""
(function() {
    if (navigator.mozNfc && navigator.mozNfc.__bridgeBacked) return;

    var nfc = {
        __bridgeBacked: true,
        enabled: false,
        available: false,
        state: 'unavailable',
        onenabled: null,
        ondisabled: null,
        ondevicetagfound: null,
        ondevicetaglost: null,
        addEventListener: function(type, cb) {
            if (typeof cb !== 'function') return;
            (listeners[type] || (listeners[type] = [])).push(cb);
        },
        removeEventListener: function(type, cb) {
            var arr = listeners[type];
            if (!arr) return;
            var i = arr.indexOf(cb);
            if (i !== -1) arr.splice(i, 1);
        },
        startPoll: function() {
            return Promise.resolve(null);
        },
        stopPoll: function() {
            return Promise.resolve(null);
        },
        readTag: function() {
            return Promise.resolve(null);
        },
        writeTag: function(text) {
            return Promise.resolve(null);
        }
    };
    var listeners = {};

    // Initial fetch
    KaiOSHost.request('getNfcInfo').then(function(data) {
        nfc.available = !!data.available;
        nfc.enabled = !!data.enabled;
        nfc.state = data.state || 'unavailable';
    }).catch(function() {});

    try {
        Object.defineProperty(navigator, 'mozNfc', {
            configurable: true,
            enumerable: true,
            get: function() { return nfc; }
        });
    } catch (_) {
        navigator.mozNfc = nfc;
    }
})();
""".trimIndent())
        }

        // Settings polyfill — allows KaiOS apps to read/write system settings
        // via navigator.mozSettings.createLock() with real bridge-backed storage
        if ("settings" in profile.availableApis) {
            apis.add("""
(function() {
    if (navigator.mozSettings && navigator.mozSettings.__bridgeBacked) return;

    var _observers = {};
    var settings = {
        __bridgeBacked: true,
        createLock: function() {
            return {
                get: function(key) {
                    return new Promise(function(resolve, reject) {
                        if (typeof key === 'object' && key !== null) {
                            // Batch get - returns all matching keys
                            KaiOSHost.request('getAllSettings').then(function(data) {
                                var result = {};
                                Object.keys(key).forEach(function(k) {
                                    result[k] = data.settings ? data.settings[k] : '';
                                });
                                resolve(result);
                            }).catch(reject);
                        } else {
                            // Single key
                            KaiOSHost.request('getSetting', { key: String(key) }).then(function(data) {
                                var result = {};
                                result[String(key)] = data.value || '';
                                resolve(result);
                            }).catch(reject);
                        }
                    });
                },
                set: function(obj) {
                    return new Promise(function(resolve, reject) {
                        if (typeof obj !== 'object' || obj === null) {
                            reject(new Error('Invalid settings object'));
                            return;
                        }
                        var keys = Object.keys(obj);
                        var pending = keys.length;
                        if (pending === 0) { resolve(); return; }
                        keys.forEach(function(k) {
                            KaiOSHost.request('setSetting', { key: k, value: obj[k] }).then(function() {
                                pending--;
                                if (pending === 0) resolve();
                            }).catch(function(e) {
                                pending--;
                                if (pending === 0) resolve();
                            });
                        });
                    });
                },
                clear: function() {
                    return Promise.resolve();
                }
            };
        },
        addObserver: function(name, cb) {
            if (!_observers[name]) _observers[name] = [];
            _observers[name].push(cb);
        },
        removeObserver: function(name, cb) {
            var arr = _observers[name];
            if (!arr) return;
            var idx = arr.indexOf(cb);
            if (idx >= 0) arr.splice(idx, 1);
        },
        onsettingchange: null
    };

    try {
        Object.defineProperty(navigator, 'mozSettings', {
            configurable: true,
            enumerable: true,
            get: function() { return settings; }
        });
    } catch (_) {
        navigator.mozSettings = settings;
    }
})();
""".trimIndent())
        }

        // WiFi polyfill — replaces the simulation shim's fake mozWifiManager with
        // a real bridge-backed implementation using Android's WifiManager
        if ("wifi" in profile.availableApis) {
            apis.add("""
(function() {
    if (navigator.mozWifiManager && navigator.mozWifiManager.__bridgeBacked) return;

    function promiseRequest(promise) {
        var req = { result: null, error: null, onsuccess: null, onerror: null };
        promise.then(function(r) {
            req.result = r;
            if (typeof req.onsuccess === 'function') req.onsuccess.call(req, { target: req });
        }).catch(function(e) {
            req.error = e;
            if (typeof req.onerror === 'function') req.onerror.call(req, { target: req });
        });
        return req;
    }

    var listeners = {};

    function buildConnectionInfo(data) {
        return {
            signalStrength: data.rssi || 0,
            relSignalStrength: Math.max(0, Math.min(100, (data.rssi || 0) + 100)),
            ipAddress: data.ipAddress || '',
            linkSpeed: data.linkSpeed || 0,
            ssid: data.ssid || '',
            bssid: data.bssid || ''
        };
    }

    function buildNetwork(scanResult) {
        return {
            ssid: scanResult.ssid || '',
            bssid: scanResult.bssid || '',
            security: scanResult.security || ['NONE'],
            known: false,
            connected: false,
            relSignalStrength: Math.max(0, Math.min(100, (scanResult.level || 0) + 100)),
            frequency: scanResult.frequency || 0
        };
    }

    var wifiManager = {
        __bridgeBacked: true,
        enabled: false,
        macAddress: '02:00:00:00:00:00',
        connection: { status: 'disconnected', network: null },
        connectionInformation: null,
        onenabled: null,
        ondisabled: null,
        onstatuschange: null,
        onconnectioninfoupdate: null,

        addEventListener: function(type, cb) {
            if (typeof cb !== 'function') return;
            (listeners[type] || (listeners[type] = [])).push(cb);
        },
        removeEventListener: function(type, cb) {
            var arr = listeners[type];
            if (!arr || !cb) return;
            var idx = arr.indexOf(cb);
            if (idx >= 0) arr.splice(idx, 1);
        },

        getNetworks: function() {
            return promiseRequest(
                KaiOSHost.request('wifiGetScanResults').then(function(data) {
                    return (data.networks || []).map(buildNetwork);
                })
            );
        },
        getKnownNetworks: function() {
            return promiseRequest(
                KaiOSHost.request('wifiGetConfiguredNetworks').then(function(data) {
                    return (data.networks || []).map(function(n) {
                        return {
                            ssid: n.ssid || '',
                            security: [n.security || 'NONE'],
                            known: true,
                            connected: false
                        };
                    });
                })
            );
        },
        associate: function(network) {
            var ssid = (network && network.ssid) || '';
            return promiseRequest(
                KaiOSHost.request('wifiConnect', { ssid: ssid })
            );
        },
        forget: function(network) {
            var ssid = (network && network.ssid) || '';
            return promiseRequest(
                KaiOSHost.request('wifiForgetNetwork', { ssid: ssid })
            );
        },
        wpsConnect: function() {
            return promiseRequest(Promise.reject({ name: 'NotSupportedError' }));
        },
        setPowerSavingMode: function() {},
        setEnabled: function(enabled) {
            var method = enabled ? 'wifiEnable' : 'wifiDisable';
            return promiseRequest(KaiOSHost.request(method));
        }
    };

    // Initial fetch
    KaiOSHost.request('getWifiInfo').then(function(data) {
        wifiManager.enabled = !!data.enabled;
        wifiManager.macAddress = data.macAddress || '02:00:00:00:00:00';
        if (data.connected) {
            wifiManager.connection = { status: 'connected', network: { ssid: data.ssid || '', security: [] } };
            wifiManager.connectionInformation = buildConnectionInfo(data);
        } else if (data.enabled) {
            wifiManager.connection = { status: 'disconnected', network: null };
        } else {
            wifiManager.connection = { status: 'disconnected', network: null };
        }
    }).catch(function() {});

    try {
        Object.defineProperty(navigator, 'mozWifiManager', {
            configurable: true,
            enumerable: true,
            get: function() { return wifiManager; }
        });
    } catch (_) {
        navigator.mozWifiManager = wifiManager;
    }
})();
""".trimIndent())
        }

        return apis.joinToString("\n")
    }

    private fun getLegacyPlatformShim(): String = """
(function() {
    function defineNavigatorProperty(name, value) {
        if (navigator[name] != null) return;
        try {
            Object.defineProperty(navigator, name, {
                configurable: true,
                enumerable: true,
                value: value
            });
        } catch (_) {
            navigator[name] = value;
        }
    }

    function asyncRequest(result, error) {
        var request = { result: null, error: null, onsuccess: null, onerror: null };
        setTimeout(function() {
            request.result = result;
            request.error = error || null;
            var callback = error ? request.onerror : request.onsuccess;
            if (typeof callback === 'function') callback.call(request, { target: request });
        }, 0);
        return request;
    }

    function fileUrl(path) {
        var normalized = String(path || '').replace(/^\/+/, '');
        if (normalized.indexOf('/') === -1) normalized = 'local-files/' + normalized;
        return '/' + normalized.split('/').map(encodeURIComponent).join('/');
    }

    function loadFile(path) {
        return fetch(fileUrl(path), { cache: 'no-store' })
            .then(function(response) {
                if (!response.ok) throw new Error('File not found');
                return response.blob();
            })
            .then(function(blob) {
                var name = String(path).split('/').pop() || 'file';
                return new File([blob], name, { type: blob.type, lastModified: Date.now() });
            });
    }

    function promiseRequest(promise) {
        var request = { result: null, error: null, onsuccess: null, onerror: null };
        promise.then(function(result) {
            request.result = result;
            if (typeof request.onsuccess === 'function') request.onsuccess.call(request, { target: request });
        }).catch(function(error) {
            request.error = error;
            if (typeof request.onerror === 'function') request.onerror.call(request, { target: request });
        });
        return request;
    }

    function enumerateFiles(sessionFiles) {
        var cursor = { result: null, error: null, onsuccess: null, onerror: null, continue: function() {} };
        fetch('/__kaios_local_files', { cache: 'no-store' })
            .then(function(response) { return response.json(); })
            .then(function(paths) {
                var names = sessionFiles ? Object.keys(sessionFiles) : [];
                for (var i = 0; i < names.length; i++) paths.push(names[i]);
                if (!paths.length) {
                    var placeholder = new Blob([], { type: 'application/octet-stream' });
                    try { Object.defineProperty(placeholder, 'name', { value: '', configurable: true }); } catch (_) {}
                    cursor.result = placeholder;
                    if (typeof cursor.onsuccess === 'function') cursor.onsuccess.call(cursor, { target: cursor });
                    return;
                }
                var index = 0;
                function deliver() {
                    if (index >= paths.length) return;
                    var path = paths[index];
                    var task = (sessionFiles && sessionFiles[path])
                        ? Promise.resolve(sessionFiles[path])
                        : loadFile(path);
                    task.then(function(file) {
                        cursor.result = file;
                        if (typeof cursor.onsuccess === 'function') cursor.onsuccess.call(cursor, { target: cursor });
                    }).catch(function(error) {
                        cursor.error = error;
                        if (typeof cursor.onerror === 'function') cursor.onerror.call(cursor, { target: cursor });
                    });
                }
                cursor.continue = function() { index += 1; deliver(); };
                deliver();
            });
        return cursor;
    }

    function storageSpaceRequest(kind) {
        if (!window.KaiOSHost || typeof window.KaiOSHost.request !== 'function') {
            return asyncRequest(kind === 'available' ? 'available' : 0, null);
        }
        return promiseRequest(
            window.KaiOSHost.request('getStorageInfo').then(function(info) {
                if (kind === 'available') return 'available';
                if (kind === 'free') return info.sdcardFreeBytes || info.appFreeBytes || 0;
                return info.sdcardTotalBytes || info.appTotalBytes || 0;
            })
        );
    }

    function createStorage(name) {
        // Bridge-backed file I/O: apps can save, read, delete, and enumerate files
        // through real device storage via the native bridge.
        var storageName = name || 'sdcard';
        return {
            storageName: storageName,
            default: true,
            available: function() { return storageSpaceRequest('available'); },
            freeSpace: function() { return storageSpaceRequest('free'); },
            usedSpace: function() { return storageSpaceRequest('used'); },
            enumerate: function() {
                var cursor = { result: null, error: null, onsuccess: null, onerror: null, continue: function() {} };
                KaiOSHost.request('listFiles', { storageName: storageName }).then(function(data) {
                    var files = data.files || [];
                    // Also merge local-files from loopback
                    return fetch('/__kaios_local_files', { cache: 'no-store' })
                        .then(function(r) { return r.json(); })
                        .then(function(localPaths) {
                            for (var i = 0; i < localPaths.length; i++) {
                                files.push({ name: localPaths[i].split('/').pop(), path: localPaths[i], size: 0, type: 'application/octet-stream' });
                            }
                            return files;
                        })
                        .catch(function() { return files; });
                }).then(function(files) {
                    if (!files.length) {
                        var placeholder = new Blob([], { type: 'application/octet-stream' });
                        try { Object.defineProperty(placeholder, 'name', { value: '', configurable: true }); } catch (_) {}
                        cursor.result = placeholder;
                        if (typeof cursor.onsuccess === 'function') cursor.onsuccess.call(cursor, { target: cursor });
                        return;
                    }
                    var index = 0;
                    function deliver() {
                        if (index >= files.length) return;
                        var entry = files[index];
                        var path = entry.path || entry.name;
                        // Fetch from storage endpoint or local-files
                        var url = path.indexOf('local-files/') === 0
                            ? '/' + path.split('/').map(encodeURIComponent).join('/')
                            : '/__kaios_storage/' + encodeURIComponent(storageName) + '/' + path.split('/').map(encodeURIComponent).join('/');
                        fetch(url, { cache: 'no-store' })
                            .then(function(r) { return r.blob(); })
                            .then(function(blob) {
                                var fileName = path.split('/').pop();
                                try {
                                    cursor.result = new File([blob], fileName, { type: blob.type || entry.type, lastModified: entry.lastModified || Date.now() });
                                } catch (_) {
                                    cursor.result = blob;
                                }
                                if (typeof cursor.onsuccess === 'function') cursor.onsuccess.call(cursor, { target: cursor });
                            })
                            .catch(function(err) {
                                cursor.error = err;
                                if (typeof cursor.onerror === 'function') cursor.onerror.call(cursor, { target: cursor });
                            });
                    }
                    cursor.continue = function() { index += 1; deliver(); };
                    deliver();
                }).catch(function(err) {
                    cursor.error = err;
                    if (typeof cursor.onerror === 'function') cursor.onerror.call(cursor, { target: cursor });
                });
                return cursor;
            },
            enumerateEditable: function() { return this.enumerate(); },
            get: function(path) {
                var key = String(path || '').replace(/^\/+/, '');
                // Try fetching from storage serve endpoint first
                return promiseRequest(
                    fetch('/__kaios_storage/' + encodeURIComponent(storageName) + '/' + key.split('/').map(encodeURIComponent).join('/'), { cache: 'no-store' })
                        .then(function(r) {
                            if (!r.ok) throw new Error('File not found');
                            return r.blob();
                        })
                        .then(function(blob) {
                            var name = key.split('/').pop() || 'file';
                            return new File([blob], name, { type: blob.type, lastModified: Date.now() });
                        })
                );
            },
            add: function(blob) {
                var key = 'file_' + Date.now();
                return this.addNamed(blob, key);
            },
            addNamed: function(blob, path) {
                var key = String(path || '').replace(/^\/+/, '');
                if (!key) return asyncRequest(null, { name: 'NoModificationAllowedError' });
                // Convert blob to Base64 and save via bridge
                return promiseRequest(
                    new Promise(function(resolve, reject) {
                        var reader = new FileReader();
                        reader.onload = function() {
                            var base64 = reader.result.split(',')[1] || '';
                            KaiOSHost.request('saveFile', {
                                storageName: storageName,
                                path: key,
                                data: base64,
                                isBase64: true
                            }).then(function(data) {
                                resolve(data.path || key);
                            }).catch(reject);
                        };
                        reader.onerror = function() { reject(reader.error); };
                        reader.readAsDataURL(blob);
                    })
                );
            },
            delete: function(path) {
                var key = String(path || '').replace(/^\/+/, '');
                return promiseRequest(
                    KaiOSHost.request('deleteFile', {
                        storageName: storageName,
                        path: key
                    }).then(function() { return null; })
                );
            },
            addEventListener: function() {},
            removeEventListener: function() {},
            onchange: null
        };
    }

    if (!navigator.getDeviceStorage) {
        navigator.getDeviceStorage = function(name) { return createStorage(name); };
    }
    if (!navigator.getDeviceStorages) {
        navigator.getDeviceStorages = function(name) { return [createStorage(name)]; };
    }

    if (!navigator.requestWakeLock) {
        navigator.requestWakeLock = function(topic) {
            var lock = {
                topic: topic || 'screen',
                locked: true,
                unlock: function() { this.locked = false; }
            };
            return lock;
        };
    }

    if (!navigator.mozApps) {
        var currentApp = {
            origin: window.location.origin,
            installOrigin: window.location.origin,
            manifestURL: window.location.origin + '/manifest.webapp',
            manifest: {
                name: document.title || 'KaiOS App',
                version: '1.0',
                type: 'privileged',
                permissions: {}
            },
            launch: function() { window.focus(); },
            checkForUpdate: function() { return asyncRequest(null, null); }
        };
        navigator.mozApps = {
            getSelf: function() { return asyncRequest(currentApp, null); },
            getInstalled: function() { return asyncRequest([currentApp], null); },
            checkInstalled: function() { return asyncRequest(currentApp, null); },
            install: function(url) { return asyncRequest(null, { name: 'NotSupportedError' }); },
            installPackage: function(url) { return asyncRequest(null, { name: 'NotSupportedError' }); },
            mgmt: {
                getAll: function() { return asyncRequest([currentApp], null); },
                oninstall: null,
                onuninstall: null
            }
        };
    }

    var network = {
        type: 'wifi',
        effectiveType: '4g',
        downlink: 10,
        rtt: 50,
        saveData: false,
        addEventListener: function() {},
        removeEventListener: function() {},
        onchange: null
    };
    defineNavigatorProperty('connection', network);
    defineNavigatorProperty('mozConnection', network);

    var mobileConnection = {
        radioState: 'enabled',
        networkSelectionMode: 'automatic',
        voice: { connected: true, emergencyCallsOnly: false, roaming: false, type: 'lte' },
        data: { connected: true, roaming: false, type: 'lte' },
        addEventListener: function() {},
        removeEventListener: function() {},
        getNetworks: function() { return asyncRequest([], null); },
        selectNetworkAutomatically: function() { return asyncRequest(null, null); }
    };
    defineNavigatorProperty('mozMobileConnection', mobileConnection);
    defineNavigatorProperty('mozMobileConnections', [mobileConnection]);

    if (navigator.permissions && navigator.permissions.query) {
        var originalQuery = navigator.permissions.query.bind(navigator.permissions);
        navigator.permissions.query = function(description) {
            var name = description && description.name;
            if (name === 'notifications' || name === 'persistent-storage') {
                return Promise.resolve({ state: 'granted', onchange: null });
            }
            return originalQuery(description);
        };
    }

    function proxyUrl(value, method) {
        if (String(method || 'GET').toUpperCase() !== 'GET') return value;
        try {
            var url = new URL(value, window.location.href);
            if ((url.protocol === 'https:' || url.protocol === 'http:') &&
                    url.origin !== window.location.origin) {
                return '/__kaios_proxy?url=' + encodeURIComponent(url.href);
            }
        } catch (_) {}
        return value;
    }

    if (window.fetch) {
        var originalFetch = window.fetch.bind(window);
        window.fetch = function(input, init) {
            if (typeof input === 'string') {
                input = proxyUrl(input, init && init.method);
            } else if (input && typeof input.url === 'string') {
                var method = (init && init.method) || input.method;
                var proxied = proxyUrl(input.url, method);
                if (proxied !== input.url) {
                    input = (typeof Request !== 'undefined' && input instanceof Request && !init)
                        ? new Request(proxied, input)
                        : proxied;
                }
            }
            return originalFetch(input, init);
        };
    }

    if (window.XMLHttpRequest) {
        var originalOpen = XMLHttpRequest.prototype.open;
        XMLHttpRequest.prototype.open = function(method, url) {
            var args = Array.prototype.slice.call(arguments);
            args[1] = proxyUrl(url, method);
            return originalOpen.apply(this, args);
        };
    }

    function keyMetadata(key) {
        var codes = {
            ArrowUp: [38, 'ArrowUp'], ArrowDown: [40, 'ArrowDown'],
            ArrowLeft: [37, 'ArrowLeft'], ArrowRight: [39, 'ArrowRight'],
            Enter: [13, 'Enter'], Backspace: [8, 'Backspace'],
            SoftLeft: [0, 'SoftLeft'], SoftRight: [0, 'SoftRight'], EndCall: [0, 'EndCall'],
            '*': [106, 'NumpadMultiply'], '#': [0, 'NumpadDivide']
        };
        if (/^[0-9]$/.test(key)) return [48 + Number(key), 'Digit' + key];
        return codes[key] || [0, String(key || '')];
    }

    function frameShouldReceiveKey() {
        var isTopFrame = window.top === window;
        if (!isTopFrame) return document.hasFocus();
        var active = document.activeElement;
        return !active || ['IFRAME', 'FRAME', 'OBJECT', 'EMBED'].indexOf(active.tagName) === -1;
    }

    function dispatchKaiOSKey(data) {
        // Guard the entire dispatch: a KaiOS app's own keydown handler may throw
        // (e.g. calling a not-yet-shimmed API like MozActivity). If that exception
        // were allowed to propagate it would abort the whole key batch and, because
        // pollKaiOSKeys chains .then(dispatchKaiOSKey), silently kill the key loop so
        // no further presses register. Isolating each key keeps input working.
        try {
            if (!frameShouldReceiveKey()) return;
            var type = data.phase === 'up' ? 'keyup' : 'keydown';
            var target = document.activeElement || document.body || document.documentElement;
            if (!target) return;
            var metadata = keyMetadata(data.key);
            var keyCode = metadata[0];
            var code = metadata[1];
            var init = {
                key: data.key,
                code: code,
                bubbles: true,
                cancelable: true,
                composed: true,
                repeat: !!data.repeat
            };
            var event = new KeyboardEvent(type, init);
            [['keyCode', keyCode], ['which', keyCode], ['charCode', 0]].forEach(function(entry) {
                try { Object.defineProperty(event, entry[0], { configurable: true, get: function() { return entry[1]; } }); }
                catch (_) {}
            });
            target.dispatchEvent(event);

            if (type === 'keydown' && !data.repeat && /^[0-9*#]$/.test(data.key)) {
                var press = new KeyboardEvent('keypress', {
                    key: data.key,
                    code: code,
                    bubbles: true,
                    cancelable: true,
                    composed: true
                });
                var charCode = data.key.charCodeAt(0);
                [['keyCode', keyCode], ['which', keyCode], ['charCode', charCode]].forEach(function(entry) {
                    try { Object.defineProperty(press, entry[0], { configurable: true, get: function() { return entry[1]; } }); }
                    catch (_) {}
                });
                target.dispatchEvent(press);
            }
        } catch (err) {
            try { console.error('KaiOS key dispatch error', err); } catch (_) {}
        }
    }

    function dispatchKaiOSKeys(events) {
        for (var i = 0; i < events.length; i++) {
            dispatchKaiOSKey(events[i]);
        }
    }

    function dispatchKaiOSMessages(messages) {
        if (!messages || !messages.length) return;
        for (var i = 0; i < messages.length; i++) {
            var msg = messages[i];
            if (!msg || !msg.name) continue;
            if (typeof window.__kaiosDeliverSystemMessage === 'function') {
                window.__kaiosDeliverSystemMessage(msg.name, msg);
            }
        }
    }

    function initialKeyCursor() {
        try {
            var script = document.currentScript;
            if (!script || !script.src) return null;
            var value = new URL(script.src, location.href).searchParams.get('keyCursor');
            return value == null ? null : Number(value);
        } catch (_) {
            return null;
        }
    }

    var keyCursor = initialKeyCursor();
    function pollKaiOSKeys() {
        var suffix = keyCursor == null ? '' : '?since=' + encodeURIComponent(String(keyCursor));
        fetch('/__kaios_keys' + suffix, { cache: 'no-store' })
            .then(function(response) { return response.json(); })
            .then(function(batch) {
                if (!batch) return;
                if (typeof batch.cursor === 'number' && isFinite(batch.cursor)) keyCursor = batch.cursor;
                if (Array.isArray(batch.events)) dispatchKaiOSKeys(batch.events);
                if (Array.isArray(batch.messages)) dispatchKaiOSMessages(batch.messages);
            })
            .then(pollKaiOSKeys)
            .catch(function() { setTimeout(pollKaiOSKeys, 250); });
    }
    pollKaiOSKeys();
})();
""".trimIndent()

    /**
     * Covers frequently-used KaiOS APIs that the legacy / platform shims don't reach.
     * Providing stubs prevents ReferenceError / TypeError on app boot and keeps
     * the app flow alive even when the underlying hardware feature is absent.
     */
    private fun getKaiOsApiShim(profile: CompatibilityProfile): String = """
(function() {
    if (window.__kaiosApiShimLoaded) return;
    window.__kaiosApiShimLoaded = true;

    // -- helpers -----------------------------------------------------------
    function noop() {}
    function asyncRequest(result, error) {
        var req = { result: null, error: null, onsuccess: null, onerror: null };
        setTimeout(function() {
            req.result = result;
            req.error = error;
            var cb = error ? req.onerror : req.onsuccess;
            if (typeof cb === 'function') cb.call(req, { target: req });
        }, 0);
        return req;
    }
    function promiseRequest(promise) {
        var req = { result: null, error: null, onsuccess: null, onerror: null };
        promise.then(function(r) {
            req.result = r;
            if (typeof req.onsuccess === 'function') req.onsuccess.call(req, { target: req });
        }).catch(function(e) {
            req.error = e;
            if (typeof req.onerror === 'function') req.onerror.call(req, { target: req });
        });
        return req;
    }
    function defineNav(name, value) {
        if (navigator[name] != null) return;
        try { Object.defineProperty(navigator, name, { configurable: true, enumerable: true, value: value }); }
        catch (_) { try { navigator[name] = value; } catch (__) {} }
    }
    function domRequestReject(msg) {
        return asyncRequest(null, { name: msg || 'NotSupportedError' });
    }

    // ---- mozL10n -----------------------------------------------------------
    // KaiOS apps bundled with l10n.js call navigator.mozL10n.get() on boot
    // and wait for .once() / .ready() to fire before rendering. A no-op
    // passthrough lets the app keep running without a real locale catalog.
    if (!navigator.mozL10n) {
        navigator.mozL10n = {
            get: function(id, args) {
                if (!id) return '';
                var result = String(id);
                if (args && typeof args === 'object') {
                    // lazy {{ arg }} substitution so at least the template shows
                    Object.keys(args).forEach(function(k) {
                        result = result.split('{{' + k + '}}').join(String(args[k]));
                    });
                }
                return result;
            },
            once: function(cb) { if (typeof cb === 'function') setTimeout(cb, 0); },
            ready: function(cb) { if (typeof cb === 'function') setTimeout(cb, 0); },
            translate: noop,
            localize: function(el, id, args) {
                if (el) { try { el.textContent = this.get(id, args); } catch (_) {} }
            },
            setAttributes: function(el, id, args) {
                if (el) el.dataset.l10nId = id;
            },
            getAttributes: function(el) {
                return el ? { id: el.dataset.l10nId, args: null } : null;
            },
            language: { code: 'en-US', direction: 'ltr' },
            formatValue: function(id, args) { return Promise.resolve(this.get(id, args)); },
            formatNumber: function(n) { return String(n); },
            DateTimeFormat: function(opts) {
                try { return new Intl.DateTimeFormat(opts && opts.locale || 'en-US', opts); }
                catch (_) { return new Intl.DateTimeFormat(); }
            }
        };
    }

    // ---- mozAlarms ----------------------------------------------------------
    // In-page timer based; also schedules a native alarm (bridge) so a
    // notification will appear if the app is closed.  When the alarm fires
    // while the page is alive the in-page timer delivers it as a system
    // message via __kaiosDeliverSystemMessage('alarm', {id, date, data}).
    // The native bridge delivery (via poll messages) is a second path; both
    // check a shared id-set to avoid double-fire.
    if (!navigator.mozAlarms) {
        var _alarmId = 0;
        var _alarms = {};
        var _firedIds = {};
        navigator.mozAlarms = {
            add: function(date, honorTimezone, data) {
                var now = Date.now();
                var target = (typeof date === 'object' && date.getTime) ? date.getTime() :
                    (typeof date === 'number') ? date : Date.parse(String(date));
                var delay = Math.max(0, target - now);
                var id = ++_alarmId;
                var alarm = { id: id, date: new Date(target), honorTimezone: !!honorTimezone, data: data };
                alarm.timer = setTimeout(function() {
                    if (_firedIds[id]) return;
                    delete _alarms[id];
                    _firedIds[id] = true;
                    if (typeof window.__kaiosDeliverSystemMessage === 'function') {
                        window.__kaiosDeliverSystemMessage('alarm', alarm);
                    }
                    // also try to cancel the native mirror so it doesn't re-fire
                    if (window.KaiosHost && typeof window.KaiosHost.request === 'function') {
                        KaiosHost.request('clearAlarm', { id: 'kaios_' + id });
                    }
                }, delay);
                _alarms[id] = alarm;
                // mirror to native for background notification
                if (window.KaiosHost && typeof window.KaiosHost.request === 'function') {
                    KaiosHost.request('setAlarm', { delay: delay, id: 'kaios_' + id });
                }
                return asyncRequest(id, null);
            },
            remove: function(id) {
                var alarm = _alarms[id];
                if (alarm) {
                    clearTimeout(alarm.timer);
                    delete _alarms[id];
                }
                if (window.KaiosHost && typeof window.KaiosHost.request === 'function') {
                    KaiosHost.request('clearAlarm', { id: 'kaios_' + id });
                }
            },
            getAll: function() {
                var list = [];
                Object.keys(_alarms).forEach(function(k) {
                    var a = _alarms[k];
                    list.push({ id: a.id, date: a.date, honorTimezone: a.honorTimezone, data: a.data });
                });
                return asyncRequest(list, null);
            }
        };
    }

    // ---- mozNotification (legacy) ----------------------------------------
    // Some older apps use navigator.mozNotification.createNotification()
    // instead of the standard Notification constructor.  Route to bridge.
    if (!navigator.mozNotification) {
        navigator.mozNotification = {
            createNotification: function(title, body, icon) {
                var n = {
                    title: title || '',
                    body: body || '',
                    icon: icon || '',
                    onclick: null,
                    onclose: null,
                    onClick: null,
                    close: noop
                };
                var shown = false;
                return {
                    title: n.title,
                    body: n.body,
                    icon: n.icon,
                    onclick: null,
                    onclose: null,
                    show: function() {
                        if (shown) return;
                        shown = true;
                        if (window.KaiosHost && typeof window.KaiosHost.request === 'function') {
                            KaiosHost.request('sendNotification', { title: n.title, body: n.body });
                        }
                    },
                    close: noop
                };
            }
        };
    }

    // ---- window.Notification (always bridge-backed) -----------------------
    // GeckoView without a webNotificationDelegate shows no UI for web
    // notifications; route everything via the host bridge.
    if (typeof window.Notification !== 'function' || !window.Notification.__kaiosPatched) {
        (function() {
            function KaiOSNotification(title, options) {
                var self = this;
                self.title = String(title || '');
                self.body = (options && options.body) || '';
                self.dir = (options && options.dir) || 'auto';
                self.lang = (options && options.lang) || '';
                self.tag = (options && options.tag) || '';
                self.icon = (options && options.icon) || '';
                self.requireInteraction = !!(options && options.requireInteraction);
                self.silent = !!(options && options.silent);
                self.data = (options && options.data) || null;
                self.onclick = null;
                self.onclose = null;
                self.onerror = null;
                self.onshow = null;
                var id = 'n_' + Date.now() + '_' + Math.random().toString(36).slice(2, 6);
                if (window.KaiosHost && typeof window.KaiosHost.request === 'function') {
                    KaiosHost.request('sendNotification', { title: self.title, body: self.body, tag: self.tag });
                }
                setTimeout(function() {
                    if (typeof self.onshow === 'function') self.onshow();
                }, 0);
                self.close = function() {
                    if (typeof self.onclose === 'function') self.onclose();
                };
            }
            KaiOSNotification.permission = 'granted';
            KaiOSNotification.requestPermission = function(cb) {
                var p = Promise.resolve('granted');
                if (typeof cb === 'function') p.then(function(r) { cb(r); });
                return p;
            };
            KaiOSNotification.__kaiosPatched = true;
            try { Object.defineProperty(window, 'Notification', { configurable: true, value: KaiOSNotification }); }
            catch (_) { window.Notification = KaiOSNotification; }
        })();
    }

    // ---- mozSettings (functional stub) -----------------------------------
    // Apps use navigator.mozSettings.createLock().get(key) to read prefs
    // like 'language.current', 'deviceinfo.os', 'ril.radio.disabled', etc.
    // Provide a safe stub that resolves empty so the app doesn't throw.
    if (!navigator.mozSettings || navigator.mozSettings === null) {
        var _observers = {};
        var settings = {
            createLock: function() {
                return {
                    get: function(key) {
                        return promiseRequest(Promise.resolve({}));
                    },
                    set: function(obj) {
                        return promiseRequest(Promise.resolve());
                    },
                    clear: function() {
                        return promiseRequest(Promise.resolve());
                    }
                };
            },
            addObserver: function(name, cb) {
                if (!_observers[name]) _observers[name] = [];
                _observers[name].push(cb);
            },
            removeObserver: function(name, cb) {
                var arr = _observers[name];
                if (!arr) return;
                var idx = arr.indexOf(cb);
                if (idx >= 0) arr.splice(idx, 1);
            },
            onsettingchange: null
        };
        defineNav('mozSettings', settings);
    }

    // ---- volumeManager ---------------------------------------------------
    defineNav('volumeManager', {
        volumeUp: noop,
        volumeDown: noop,
        requestShow: noop,
        requestVolumeStatus: function() {
            return Promise.resolve({ volume: 1, max: 15 });
        },
        addEventListener: noop,
        removeEventListener: noop,
        onvolumechange: null
    });

    // ---- DataStore API ---------------------------------------------------
    if (!navigator.getDataStores) {
        navigator.getDataStores = function(name, owner) {
            return promiseRequest(Promise.resolve([]));
        };
    }

    // ---- mozIccManager ---------------------------------------------------
    defineNav('mozIccManager', {
        iccIds: [],
        getIccById: function() { return null; },
        addEventListener: noop,
        removeEventListener: noop,
        oniccdetected: null,
        oniccundetected: null,
        onstkcommand: null,
        onstksessionend: null,
        oncardstatechange: null
    });

    // ---- mozWifiManager --------------------------------------------------
    defineNav('mozWifiManager', {
        enabled: false,
        macAddress: '00:00:00:00:00:00',
        connection: { status: 'disconnected', network: null },
        connectionInformation: null,
        getNetworks: function() { return domRequestReject(null); },
        getKnownNetworks: function() { return domRequestReject(null); },
        associate: function() { return domRequestReject(null); },
        forget: function() { return domRequestReject(null); },
        wpsConnect: function() { return domRequestReject(null); },
        setPowerSavingMode: noop,
        addEventListener: noop,
        removeEventListener: noop,
        onenabled: null,
        ondisabled: null,
        onstatuschange: null,
        onconnectioninfoupdate: null
    });

    // ---- mozBluetooth ----------------------------------------------------
    defineNav('mozBluetooth', {
        enabled: false,
        getDefaultAdapter: function() { return domRequestReject('Bluetooth not available'); },
        getAdapters: function() { return domRequestReject(null); },
        addEventListener: noop,
        removeEventListener: noop,
        onattributechanged: null,
        onadapteradded: null
    });

    // ---- mozDownloadManager ---------------------------------------------
    // Firefox OS / KaiOS exposed downloads here. It is bridge-backed: the native
    // DownloadService also receives downloads the engine starts while browsing
    // (ContentDelegate.onExternalResponse), so a page's list matches what the
    // user actually has in their Downloads folder.
    var downloadManager = (function() {
        var listeners = {};
        var manager = {
            downloads: [],
            ondownloadstart: null
        };

        function emit(type, download) {
            var evt = { type: type, download: download, target: manager };
            var on = manager['on' + type];
            if (typeof on === 'function') { try { on.call(manager, evt); } catch (_) {} }
            var arr = listeners[type];
            if (arr) {
                for (var i = 0; i < arr.length; i++) {
                    try { arr[i].call(manager, evt); } catch (_) {}
                }
            }
        }

        function request(method, params) {
            if (!window.KaiOSHost || typeof window.KaiOSHost.request !== 'function') {
                return Promise.reject(new Error('Host bridge unavailable'));
            }
            return window.KaiOSHost.request(method, params || {});
        }

        manager.addEventListener = function(type, handler) {
            if (typeof handler !== 'function') return;
            (listeners[type] || (listeners[type] = [])).push(handler);
        };
        manager.removeEventListener = function(type, handler) {
            var arr = listeners[type];
            if (!arr) return;
            var i = arr.indexOf(handler);
            if (i !== -1) arr.splice(i, 1);
        };

        manager.getDownloads = function() {
            return request('listDownloads').then(function(result) {
                manager.downloads = (result && result.downloads) || [];
                return manager.downloads;
            });
        };

        /** Non-standard but the only way a page can start one itself. */
        manager.download = function(url, filename) {
            return request('startDownload', { url: url, filename: filename })
                .then(function(record) {
                    emit('downloadstart', record);
                    return record;
                });
        };

        manager.pause = function() { return Promise.reject(new Error('NotSupportedError')); };
        manager.resume = function() { return Promise.reject(new Error('NotSupportedError')); };

        manager.remove = function(download) {
            var id = download && (download.id !== undefined ? download.id : download);
            return request('removeDownload', { id: id });
        };
        manager.adoptDownload = function() { return Promise.reject(new Error('NotSupportedError')); };
        manager.clearAllDone = function() {
            return manager.getDownloads().then(function(list) {
                var done = list.filter(function(d) { return d.state !== 'downloading'; });
                return Promise.all(done.map(function(d) { return manager.remove(d); }));
            });
        };

        // Non-standard helper so an app can stop a running transfer.
        manager.cancel = function(download) {
            var id = download && (download.id !== undefined ? download.id : download);
            return request('cancelDownload', { id: id });
        };

        return manager;
    })();
    defineNav('mozDownloadManager', downloadManager);

    // ---- mozFMRadio (+ alias mozFMManager) -------------------------------
    // Backed by the native FmRadioService rather than emulated in JS.
    //
    // The previous version reported the antenna as always present, plus a
    // constant full signal. KaiOS radio apps scan the band by stepping the
    // frequency and keeping every point whose signal clears a threshold, so a
    // constant signal made a scan "find" a station at all ~205 channel steps
    // while no audio ever played. State now comes from the tuner, and when the
    // device exposes none, enable() rejects with the real reason.
    var fmRadio = (function() {
        var listeners = {};
        var pollTimer = null;

        var radio = {
            enabled: false,
            frequency: 87.5,
            frequencyLowerBound: 87.5,
            frequencyUpperBound: 108.0,
            channelWidth: 0.1,
            antennaAvailable: false,
            signalStrength: 0,
            onfrequencychange: null,
            onenabled: null,
            ondisabled: null,
            onsignalstrengthchange: null,
            onantennaavailablechange: null,
            ontunerstatechange: null,
            // Non-standard, but the only way a page can tell "no FM hardware"
            // apart from "tuner busy" and show the user something useful.
            tunerAvailable: false,
            unavailableReason: null
        };

        function emit(type) {
            var evt = { type: type, target: radio };
            var on = radio['on' + type];
            if (typeof on === 'function') { try { on.call(radio, evt); } catch (_) {} }
            var arr = listeners[type];
            if (arr) {
                for (var i = 0; i < arr.length; i++) {
                    try { arr[i].call(radio, evt); } catch (_) {}
                }
            }
        }

        // Copies native state onto the object and fires only the events whose
        // value actually changed, so listeners are not spammed by polling.
        function apply(state) {
            if (!state) return;
            var wasEnabled = radio.enabled;
            var oldFrequency = radio.frequency;
            var oldSignal = radio.signalStrength;
            var oldAntenna = radio.antennaAvailable;

            radio.tunerAvailable = !!state.tunerAvailable;
            radio.unavailableReason = state.unavailableReason || null;
            radio.enabled = !!state.enabled;
            radio.antennaAvailable = !!state.antennaAvailable;
            if (typeof state.frequency === 'number') radio.frequency = state.frequency;
            if (typeof state.frequencyLowerBound === 'number') radio.frequencyLowerBound = state.frequencyLowerBound;
            if (typeof state.frequencyUpperBound === 'number') radio.frequencyUpperBound = state.frequencyUpperBound;
            if (typeof state.channelWidth === 'number') radio.channelWidth = state.channelWidth;
            if (typeof state.signalStrength === 'number') radio.signalStrength = state.signalStrength;

            if (radio.enabled !== wasEnabled) emit(radio.enabled ? 'enabled' : 'disabled');
            if (radio.frequency !== oldFrequency) emit('frequencychange');
            if (radio.signalStrength !== oldSignal) {
                emit('signalstrengthchange');
                emit('tunerstatechange');
            }
            if (radio.antennaAvailable !== oldAntenna) emit('antennaavailablechange');
        }

        function request(method, params) {
            if (!window.KaiOSHost || typeof window.KaiOSHost.request !== 'function') {
                return Promise.reject(new Error('Host bridge unavailable'));
            }
            return window.KaiOSHost.request(method, params || {});
        }

        // Bridges a native call onto the DOMRequest shape KaiOS apps expect.
        function domRequest(method, params) {
            var req = {
                readyState: 'pending',
                result: null,
                error: null,
                onsuccess: null,
                onerror: null
            };
            request(method, params).then(function(state) {
                apply(state);
                req.readyState = 'done';
                req.result = state;
                if (typeof req.onsuccess === 'function') {
                    try { req.onsuccess({ target: req }); } catch (_) {}
                }
            }).catch(function(error) {
                req.readyState = 'done';
                req.error = { name: 'OperationError', message: (error && error.message) || 'FM radio error' };
                if (typeof req.onerror === 'function') {
                    try { req.onerror({ target: req }); } catch (_) {}
                }
            });
            return req;
        }

        function startPolling() {
            if (pollTimer) return;
            pollTimer = setInterval(function() {
                request('getFmRadioState').then(apply).catch(function() {});
            }, 1000);
        }

        radio.addEventListener = function(type, handler) {
            if (typeof handler !== 'function') return;
            (listeners[type] || (listeners[type] = [])).push(handler);
        };
        radio.removeEventListener = function(type, handler) {
            var arr = listeners[type];
            if (!arr) return;
            var i = arr.indexOf(handler);
            if (i !== -1) arr.splice(i, 1);
        };

        radio.enable = function(freq) {
            return domRequest('fmRadioEnable', { frequency: freq });
        };
        radio.disable = function() {
            return domRequest('fmRadioDisable');
        };
        radio.setFrequency = function(freq) {
            return domRequest('fmRadioSetFrequency', { frequency: freq });
        };
        radio.seekUp = function() {
            return domRequest('fmRadioSeek', { direction: 'up' });
        };
        radio.seekDown = function() {
            return domRequest('fmRadioSeek', { direction: 'down' });
        };
        radio.cancelSeek = function() {
            return domRequest('fmRadioCancelSeek');
        };
        radio.setAntenna = function(mode) {
            return domRequest('fmRadioSetAntenna', { mode: mode });
        };

        // Seed real state before the app reads antennaAvailable on boot.
        request('getFmRadioState').then(function(state) {
            apply(state);
            startPolling();
        }).catch(function() {});

        return radio;
    })();
    defineNav('mozFMRadio', fmRadio);
    defineNav('mozFMManager', fmRadio);

    // ---- mozMobileMessage ------------------------------------------------
    defineNav('mozMobileMessage', {
        send: function(number, message) { return domRequestReject('NotSupportedError'); },
        getMessage: function(id) { return domRequestReject(null); },
        getMessages: function(filter) { return domRequestReject(null); },
        delete: function(id) { return domRequestReject(null); },
        markMessageRead: function(id) { return domRequestReject(null); },
        getSegmentInfoForText: function(text) {
            return asyncRequest({ segments: 1, charsAvailableInLastSegment: 153 }, null);
        },
        addEventListener: noop,
        removeEventListener: noop,
        onreceived: null,
        onsending: null,
        onsent: null,
        onfailed: null,
        ondeliverysuccess: null,
        onreadsuccess: null
    });

    // ---- mozPay ----------------------------------------------------------
    defineNav('mozPay', {
        pay: function(jwts) { return domRequestReject('NotSupportedError'); }
    });

    // ---- mozTimeManager --------------------------------------------------
    defineNav('mozTimeManager', {
        set: function(time) { return asyncRequest(null, null); }
    });

    // ---- getKaiAd stub ---------------------------------------------------
    // KaiOS store apps often include the KaiAds script.  When offline the
    // SDK fails to load and getKaiAd is undefined; provide a stub that
    // immediately errors so the app can continue (instead of hanging).
    if (typeof window.getKaiAd !== 'function') {
        window.getKaiAd = function(config) {
            setTimeout(function() {
                if (config && typeof config.onerror === 'function') {
                    config.onerror(1);
                } else if (config && typeof config.onready === 'function') {
                    config.onready({ call: noop });
                }
            }, 0);
        };
    }

    // ---- mozAlarms bridge-delivery hook (see poll loop) ------------------
    // If native alarm fires while page is alive, the poll loop delivers a
    // message.  Guard against double-fire with the _firedIds set.
    var _origDeliver = window.__kaiosDeliverSystemMessage;
    window.__kaiosDeliverSystemMessage = function(name, msg) {
        if (name === 'alarm' && msg && msg.id && _firedIds && _firedIds[msg.id]) {
            return; // already handled by in-page timer
        }
        if (name === 'alarm' && msg && msg.id && _firedIds) {
            _firedIds[msg.id] = true;
            delete _alarms[msg.id];
        }
        if (typeof _origDeliver === 'function') _origDeliver(name, msg);
    };
})();
""".trimIndent()

    private fun getKaiOsPlatformShim(profile: CompatibilityProfile): String = """
(function() {
    if (window.__kaiosPlatformShimLoaded) return;
    window.__kaiosPlatformShimLoaded = true;

    function noop() {}

    // ---- MozActivity ---------------------------------------------------------
    // Apps fire activities (share, pick, open URL...) via `new MozActivity({...})`.
    // Provide a DOMRequest-like object so `.then`/`onsuccess`/`onerror` never throw.
    if (typeof window.MozActivity === 'undefined') {
        function MozActivity(options) {
            var self = this;
            self.readyState = 'pending';
            self.result = null;
            self.error = null;
            self.onsuccess = null;
            self.onerror = null;
            var handlers = { success: [], error: [] };
            self.then = function(onFulfilled, onRejected) {
                if (typeof onFulfilled === 'function') handlers.success.push(onFulfilled);
                if (typeof onRejected === 'function') handlers.error.push(onRejected);
                return self;
            };
            self.catch = function(onRejected) { return self.then(null, onRejected); };

            // Route known activities through the host bridge when possible; otherwise
            // resolve as a harmless no-op so app flow continues.
            var name = options && options.name;
            var data = (options && options.data) || {};
            function settleError(message) {
                self.readyState = 'done';
                self.error = { name: 'NotSupportedError', message: message || ('Activity not supported: ' + name) };
                setTimeout(function() {
                    if (typeof self.onerror === 'function') { try { self.onerror.call(self, { target: self }); } catch (_) {} }
                    handlers.error.forEach(function(cb) { try { cb(self.error); } catch (_) {} });
                }, 0);
            }
            function settleSuccess(result) {
                self.readyState = 'done';
                self.result = result == null ? null : result;
                setTimeout(function() {
                    if (typeof self.onsuccess === 'function') { try { self.onsuccess.call(self, { target: self }); } catch (_) {} }
                    handlers.success.forEach(function(cb) { try { cb(self.result); } catch (_) {} });
                }, 0);
            }

            try {
                if (name === 'open' || name === 'view') {
                    var url = data.url || data.href;
                    if (url) { try { window.open(url, '_blank'); } catch (_) {} }
                    settleSuccess(null);
                } else if (name === 'dial' || name === 'new' || name === 'websms/sendMessage') {
                    // Telephony/SMS activities are not available; resolve quietly.
                    settleSuccess(null);
                } else if (window.KaiOSHost && typeof window.KaiOSHost.request === 'function') {
                    window.KaiOSHost.request('activity', { name: name, data: data })
                        .then(settleSuccess)
                        .catch(function(e) { settleSuccess(null); });
                } else {
                    settleSuccess(null);
                }
            } catch (e) {
                settleError(e && e.message);
            }
        }
        window.MozActivity = MozActivity;
        try { window.WebActivity = window.WebActivity || MozActivity; } catch (_) {}
    }

    // ---- navigator.hasFeature ------------------------------------------------
    // KaiOS.js and others call navigator.hasFeature('...') during init.
    if (typeof navigator.hasFeature !== 'function') {
        try {
            Object.defineProperty(navigator, 'hasFeature', {
                configurable: true,
                value: function(feature) { return Promise.resolve(false); }
            });
        } catch (_) {
            navigator.hasFeature = function(feature) { return Promise.resolve(false); };
        }
    }

    // ---- navigator.getFeature (sync-ish companion used by some apps) ----------
    if (typeof navigator.getFeature !== 'function') {
        try {
            Object.defineProperty(navigator, 'getFeature', {
                configurable: true,
                value: function(feature) { return Promise.resolve(null); }
            });
        } catch (_) {
            navigator.getFeature = function(feature) { return Promise.resolve(null); };
        }
    }

    // ---- System message handlers --------------------------------------------
    // navigator.mozSetMessageHandler / mozHasPendingMessage are used by apps to
    // register for alarms, notifications, activity requests, etc.
    var messageHandlers = {};
    if (typeof navigator.mozSetMessageHandler !== 'function') {
        navigator.mozSetMessageHandler = function(name, handler) {
            messageHandlers[name] = handler;
        };
    }
    if (typeof navigator.mozHasPendingMessage !== 'function') {
        navigator.mozHasPendingMessage = function(name) { return false; };
    }
    window.__kaiosDeliverSystemMessage = function(name, message) {
        var handler = messageHandlers[name];
        if (typeof handler === 'function') {
            try { handler(message); } catch (_) {}
        }
    };

    // ---- Idle observers ------------------------------------------------------
    if (typeof navigator.addIdleObserver !== 'function') {
        navigator.addIdleObserver = noop;
    }
    if (typeof navigator.removeIdleObserver !== 'function') {
        navigator.removeIdleObserver = noop;
    }

    // ---- Audio channel manager ----------------------------------------------
    if (!navigator.mozAudioChannelManager) {
        navigator.mozAudioChannelManager = {
            headphones: false,
            volumeControlChannel: 'normal',
            addEventListener: noop,
            removeEventListener: noop,
            onheadphoneschange: null
        };
    }

    // ---- Telephony / power / misc stubs so apps don't crash on access --------
    function defineIfMissing(name, value) {
        if (navigator[name] != null) return;
        try {
            Object.defineProperty(navigator, name, { configurable: true, enumerable: true, value: value });
        } catch (_) {
            try { navigator[name] = value; } catch (__) {}
        }
    }

    defineIfMissing('mozTelephony', {
        active: null,
        calls: [],
        dial: function() { return Promise.resolve(null); },
        addEventListener: noop,
        removeEventListener: noop
    });

    defineIfMissing('mozPower', {
        screenEnabled: true,
        screenBrightness: 1,
        addWakeLockListener: noop,
        removeWakeLockListener: noop,
        powerOff: noop,
        reboot: noop
    });

    // mozSettings is provided by the KaiOS API shim with a functional stub.

    // ---- Screen orientation lock is often called and must not throw ----------
    try {
        if (screen && screen.orientation && typeof screen.orientation.lock !== 'function') {
            screen.orientation.lock = function() { return Promise.resolve(); };
        }
        if (screen && screen.orientation && typeof screen.orientation.unlock !== 'function') {
            screen.orientation.unlock = noop;
        }
        if (screen && typeof screen.mozLockOrientation !== 'function') {
            screen.mozLockOrientation = function() { return true; };
        }
        if (screen && typeof screen.mozUnlockOrientation !== 'function') {
            screen.mozUnlockOrientation = function() { return true; };
        }
        // Firefox OS shipped these on window as well as screen.
        if (typeof window.mozLockOrientation !== 'function') {
            window.mozLockOrientation = function() { return true; };
        }
        if (typeof window.mozUnlockOrientation !== 'function') {
            window.mozUnlockOrientation = function() { return true; };
        }
    } catch (_) {}

    // ---- Wake locks ----------------------------------------------------------
    // Firefox OS exposed navigator.requestWakeLock; some KaiOS builds only ever
    // shipped the vendor-prefixed name, and apps feature-detect one or the other.
    if (typeof navigator.mozRequestWakeLock !== 'function') {
        navigator.mozRequestWakeLock = function(topic) {
            if (typeof navigator.requestWakeLock === 'function') {
                return navigator.requestWakeLock(topic);
            }
            return { topic: topic || 'screen', unlock: noop };
        };
    }

    // ---- Gamepads ------------------------------------------------------------
    // Keypad games call navigator.getGamepads() unconditionally during their input
    // poll. GeckoView can leave it undefined, which throws on the first frame.
    if (typeof navigator.getGamepads !== 'function') {
        navigator.getGamepads = function() { return []; };
    }
    if (typeof navigator.mozGetGamepads !== 'function') {
        navigator.mozGetGamepads = function() { return navigator.getGamepads(); };
    }

    // ---- Web Share -----------------------------------------------------------
    // Routed through MozActivity so a share request reaches the Android share
    // sheet instead of rejecting outright.
    if (typeof navigator.share !== 'function') {
        navigator.share = function(data) {
            var payload = data || {};
            return new Promise(function(resolve, reject) {
                try {
                    var activity = new window.MozActivity({
                        name: 'share',
                        data: {
                            type: 'text/plain',
                            number: 1,
                            title: payload.title || '',
                            text: payload.text || '',
                            url: payload.url || ''
                        }
                    });
                    activity.onsuccess = function() { resolve(); };
                    activity.onerror = function() {
                        reject(new Error((activity.error && activity.error.name) || 'AbortError'));
                    };
                } catch (e) {
                    reject(e);
                }
            });
        };
    }
    if (typeof navigator.canShare !== 'function') {
        navigator.canShare = function(data) {
            if (!data) return false;
            return !!(data.title || data.text || data.url);
        };
    }
})();
""".trimIndent()

    companion object {
        /**
         * Cache of assembled shim scripts keyed by compatibility-profile id.
         * The script is deterministic per profile, so caching it avoids
         * rebuilding a large string on every app launch.
         */
        private val cache = java.util.concurrent.ConcurrentHashMap<String, String>()
    }
}
