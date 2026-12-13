import 'dart:convert';
import 'dart:ffi';
import 'dart:io';
import 'dart:isolate';
import 'package:ffi/ffi.dart';

typedef _IdjInitNative = Pointer<Utf8> Function(Pointer<Utf8>);
typedef _IdjInitDart = Pointer<Utf8> Function(Pointer<Utf8>);

typedef _IdjInvokeNative = Pointer<Utf8> Function(Pointer<Utf8>, Pointer<Utf8>);
typedef _IdjInvokeDart = Pointer<Utf8> Function(Pointer<Utf8>, Pointer<Utf8>);

typedef _IdjFreeNative = Void Function(Pointer<Utf8>);
typedef _IdjFreeDart = void Function(Pointer<Utf8>);

typedef _IdjProxyPortNative = Uint16 Function();
typedef _IdjProxyPortDart = int Function();

class RpcException implements Exception {
  final String code;
  final String message;

  const RpcException(this.code, this.message);

  @override
  String toString() => '[$code] $message';
}

/// Typed asynchronous FFI bridge to `libidj_core` (Rust).
/// All RPC invocations execute inside worker Isolates so the 120fps Flutter UI thread never stalls.
class IdjCoreBridge {
  static final RegExp _unauthDomainRe = RegExp(r'\[UNAUTH_DOMAIN:([^:\]]+):([^:\]]+)\]\s*');

  final String _libPath;
  int _proxyPort = 0;
  String _appVersion = '';
  Future<bool> Function(String pluginId, String host)? onUnauthorizedDomain;

  /// Batch variant: one prompt authorizing several newly discovered line
  /// domains at once. Falls back to per-host [onUnauthorizedDomain] prompts.
  Future<bool> Function(String pluginId, List<String> hosts)?
  onUnauthorizedDomains;

  IdjCoreBridge._(this._libPath);

  int get proxyPort => _proxyPort;
  String get appVersion => _appVersion;

  static String resolveLibraryPath() {
    final exeDir = File(Platform.resolvedExecutable).parent.path;
    final candidates = <String>[];
    if (Platform.isMacOS) {
      candidates.addAll([
        '$exeDir/../Frameworks/libidj_core.dylib',
        '$exeDir/../Resources/libidj_core.dylib',
        '${Directory.current.path}/rust/target/release/libidj_core.dylib',
        '${Directory.current.path}/rust/target/debug/libidj_core.dylib',
        '${Directory.current.path}/desktop/rust/target/release/libidj_core.dylib',
        '${Directory.current.path}/desktop/rust/target/debug/libidj_core.dylib',
      ]);
    } else if (Platform.isWindows) {
      candidates.addAll([
        '$exeDir\\idj_core.dll',
        '${Directory.current.path}\\rust\\target\\release\\idj_core.dll',
        '${Directory.current.path}\\rust\\target\\debug\\idj_core.dll',
      ]);
    } else {
      candidates.addAll([
        '$exeDir/lib/libidj_core.so',
        '${Directory.current.path}/rust/target/release/libidj_core.so',
        '${Directory.current.path}/rust/target/debug/libidj_core.so',
      ]);
    }
    for (final p in candidates) {
      if (File(p).existsSync()) return p;
    }
    if (Platform.isMacOS) return 'libidj_core.dylib';
    if (Platform.isWindows) return 'idj_core.dll';
    return 'libidj_core.so';
  }

  static Future<IdjCoreBridge> initialize(String dataDir) async {
    final path = resolveLibraryPath();
    final bridge = IdjCoreBridge._(path);
    final res = await Isolate.run(() => _ffiInit(path, dataDir));
    final parsed = jsonDecode(res) as Map<String, dynamic>;
    if (parsed['ok'] != true) {
      final err = (parsed['error'] as Map?) ?? const {};
      throw RpcException(
        (err['code'] ?? 'E_INIT').toString(),
        (err['message'] ?? 'Rust Core 初始化失败').toString(),
      );
    }
    final data = (parsed['data'] as Map?) ?? const {};
    bridge._proxyPort = (data['proxyPort'] as num?)?.toInt() ?? 0;
    bridge._appVersion = (data['appVersion'] ?? '').toString().trim();
    return bridge;
  }

  Future<dynamic> invoke(String method, [Map<String, dynamic> params = const {}]) async {
    final libPath = _libPath;
    final paramsJson = jsonEncode(params);
    for (var attempt = 0; attempt < 6; attempt++) {
      final raw = await Isolate.run(() => _ffiInvoke(libPath, method, paramsJson));
      final parsed = jsonDecode(raw) as Map<String, dynamic>;
      if (parsed['ok'] == true) {
        return parsed['data'];
      }
      final err = (parsed['error'] as Map?) ?? const {};
      final code = (err['code'] ?? 'E_INTERNAL').toString();
      final rawMsg = (err['message'] ?? '未知错误').toString();
      if (code == 'E_PERMISSION' &&
          method != 'plugin.add_domain' &&
          (onUnauthorizedDomains != null || onUnauthorizedDomain != null) &&
          attempt < 5) {
        // A plugin may report several new line domains at once; collect all
        // markers (grouped by plugin) and authorize them in one prompt.
        final byPlugin = <String, List<String>>{};
        for (final match in _unauthDomainRe.allMatches(rawMsg)) {
          final pluginId = match.group(1) ?? '';
          final host = match.group(2) ?? '';
          if (pluginId.isEmpty || host.isEmpty) continue;
          final hosts = byPlugin.putIfAbsent(pluginId, () => []);
          if (!hosts.contains(host)) hosts.add(host);
        }
        if (byPlugin.isNotEmpty) {
          var allGranted = true;
          for (final entry in byPlugin.entries) {
            bool granted;
            if (onUnauthorizedDomains != null) {
              granted = await onUnauthorizedDomains!(entry.key, entry.value);
            } else {
              granted = true;
              for (final host in entry.value) {
                if (!await onUnauthorizedDomain!(entry.key, host)) {
                  granted = false;
                  break;
                }
              }
            }
            if (!granted) {
              allGranted = false;
              break;
            }
          }
          if (allGranted) {
            continue;
          }
        }
      }
      final cleanMsg = rawMsg.replaceAll(_unauthDomainRe, '');
      throw RpcException(code, cleanMsg);
    }
    throw const RpcException('E_PERMISSION', '域名授权重试次数超限');
  }

  static String _ffiInit(String libPath, String dataDir) {
    final dylib = DynamicLibrary.open(libPath);
    final initFn = dylib.lookupFunction<_IdjInitNative, _IdjInitDart>('idj_init');
    final freeFn = dylib.lookupFunction<_IdjFreeNative, _IdjFreeDart>('idj_free_string');
    final dirPtr = dataDir.toNativeUtf8();
    try {
      final resPtr = initFn(dirPtr);
      try {
        return resPtr.toDartString();
      } finally {
        freeFn(resPtr);
      }
    } finally {
      calloc.free(dirPtr);
    }
  }

  static String _ffiInvoke(String libPath, String method, String paramsJson) {
    final dylib = DynamicLibrary.open(libPath);
    final invokeFn = dylib.lookupFunction<_IdjInvokeNative, _IdjInvokeDart>('idj_invoke');
    final freeFn = dylib.lookupFunction<_IdjFreeNative, _IdjFreeDart>('idj_free_string');
    final mPtr = method.toNativeUtf8();
    final pPtr = paramsJson.toNativeUtf8();
    try {
      final resPtr = invokeFn(mPtr, pPtr);
      try {
        return resPtr.toDartString();
      } finally {
        freeFn(resPtr);
      }
    } finally {
      calloc.free(mPtr);
      calloc.free(pPtr);
    }
  }

  int readProxyPortSync() {
    final dylib = DynamicLibrary.open(_libPath);
    final fn = dylib.lookupFunction<_IdjProxyPortNative, _IdjProxyPortDart>('idj_proxy_port');
    return fn();
  }
}
