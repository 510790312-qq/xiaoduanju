import Foundation

#if DEBUG
/// Simulator / UI-test hooks (DEBUG only; nothing here exists in Release):
/// - `STV_PLUGINS_RESET=1` wipes installed plugins first.
/// - `STV_PLUGINS=bundled` installs the bundled `.idjplugin`s (non-adult ones unless `STV_PLUGINS_ADULT=1`).
/// - `STV_PLUGIN_DEMO=1` installs a neutral demo comic plugin (example domains, used for screenshots).
/// - `STV_PLUGIN_CONSENT_DEMO=1` opens the update consent sheet for the demo plugin (permission diff screenshot).
enum DebugPlugins {
    static let demoID = "com.example.demo.comics"

    static func demoManifest(version: String, extra: Bool) -> [String: Any] {
        var http = ["demo-comics.example.com"]
        if extra { http.append("cdn.demo-comics.example.net") }
        return ["schema": 1, "id": demoID, "name": "示例漫画（演示）", "version": version, "author": ["name": "i短剧示例"],
                "description": "演示用的全年龄漫画插件：只访问示例域名，用来展示安装 / 权限 / 更新流程。",
                "type": "comic", "adult": false, "language": ["zh"], "minAppVersion": "1.5", "entry": "main.js",
                "permissions": ["http": http, "media": http, "cloudflare": extra, "storage": true, "login": false],
                "capabilities": ["home", "category", "search", "detail", "pages"],
                "settings": [["key": "lang", "name": "语言", "type": "select", "default": "简体", "options": ["简体", "繁體"]]]]
    }
    static let demoJS = """
    export default {
      async home() { return { categories: [{ id: 'new', name: '最新' }], items: [] }; },
      async category() { return { items: [], hasMore: false }; },
      async search() { return { items: [], hasMore: false }; },
      async detail({ id }) { return { title: id, chapters: [] }; },
      async pages() { return { images: [] }; }
    };
    """

    static func demoBundle(version: String, extra: Bool) -> Data {
        (try? JSONSerialization.data(withJSONObject: ["manifest": demoManifest(version: version, extra: extra), "files": ["main.js": demoJS]])) ?? Data()
    }

    static func demoPending(update: Bool) -> PendingInstall? {
        try? PluginInstaller.prepare(bundle: demoBundle(version: update ? "1.1.0" : "1.0.0", extra: update), origin: "https://demo-comics.example.com/plugin.idjplugin")
    }

    @MainActor static func seedIfRequested(_ store: PluginStore) {
        let env = ProcessInfo.processInfo.environment
        if env["STV_PLUGINS_RESET"] == "1" {
            for p in store.plugins { store.uninstall(p.id) }
            for s in store.subscriptions { store.removeSubscription(s.url) }
        }
        // DEBUG-only local test bundle; still passes the ordinary integrity / sandbox installer.
        if let path = env["STV_PLUGIN_FILE"] {
            do { try store.commit(try PluginInstaller.prepare(bundle: Data(contentsOf: URL(fileURLWithPath: path)), origin: "debug-local-test")) }
            catch { NSLog("[DebugPlugins] local test import: \(error)") }
        }
        if env["STV_PLUGINS"] == "bundled" {
            let adult = env["STV_PLUGINS_ADULT"] == "1"
            for b in PluginInstaller.bundled() where adult || !b.manifest.adult {
                guard store.plugin(b.manifest.id) == nil else { continue }
                do { try store.commit(try PluginInstaller.prepare(bundle: b.data, origin: "bundled:" + b.name)) }
                catch { NSLog("[DebugPlugins] \(b.name): \(error)") }
            }
        }
        if env["STV_PLUGIN_DEMO"] == "1" || env["STV_PLUGIN_CONSENT_DEMO"] == "1", store.plugin(demoID) == nil, let p = demoPending(update: false) {
            try? store.commit(p)
            PluginLog.add(demoID, "200 GET demo-comics.example.com/ · 18342B · 212ms")
            PluginLog.add(demoID, "✕ 拦截 192.168.1.1 · 不允许直接访问 IP：192.168.1.1")
            PluginLog.add(demoID, "✕ 跳转被拦截 demo-comics.example.com → tracker.example.org")
        }
    }
}
#endif
