import 'dart:async';
import 'package:flutter/material.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:local_auth/local_auth.dart';
import 'theme.dart';

/// Optional fingerprint / face lock over voicemail, call history, contacts, account settings
/// and making calls. Answering never waits for it, and neither does 911.
class AppLock extends ChangeNotifier with WidgetsBindingObserver {
  AppLock._() { WidgetsBinding.instance.addObserver(this); }
  static final AppLock I = AppLock._();
  static const _grace = Duration(minutes: 1);   // a quick app switch doesn't ask again
  final _auth = LocalAuthentication();
  final _store = const FlutterSecureStorage(aOptions: AndroidOptions(encryptedSharedPreferences: true, resetOnError: true));

  bool enabled = false, _open = false, _asking = false;
  DateTime? _left;
  late final Future<void> ready = _load();

  bool get locked => enabled && !_open;

  Future<void> _load() async {
    try { enabled = await _store.read(key: 'app_lock') == '1'; } catch (_) {}   // never block startup
    notifyListeners();
  }

  /// Whether this phone has a fingerprint, face or screen lock we can ask for.
  Future<bool> get supported async {
    try { return await _auth.isDeviceSupported(); } catch (_) { return false; }
  }

  Future<bool> _ask(String why) async {
    if (_asking) return false;
    _asking = true;
    try {
      // Falls back to the phone's own PIN, so a wet finger never locks anyone out.
      return await _auth.authenticate(localizedReason: why, persistAcrossBackgrounding: true);
    } catch (_) {
      return false;
    } finally { _asking = false; }
  }

  Future<bool> unlock() async {
    if (!locked) return true;
    _open = await _ask('Unlock NovaLink Voice');
    notifyListeners();
    return _open;
  }

  /// Turning it on or off both need the fingerprint.
  Future<bool> setEnabled(bool on) async {
    if (!await _ask(on ? 'Turn on fingerprint or face unlock' : 'Turn off fingerprint or face unlock')) return false;
    await _store.write(key: 'app_lock', value: on ? '1' : '0');
    enabled = on; _open = true;
    notifyListeners();
    return true;
  }

  /// Signing out clears the setting with everything else.
  void reset() { enabled = false; _open = false; notifyListeners(); }

  @override
  void didChangeAppLifecycleState(AppLifecycleState s) {
    if (s == AppLifecycleState.paused) {
      _left = DateTime.now();
    } else if (s == AppLifecycleState.resumed && _left != null) {
      if (DateTime.now().difference(_left!) > _grace && _open && !_asking) { _open = false; notifyListeners(); }
      _left = null;
    }
  }
}

/// Shows [child] only while unlocked. The child isn't even built before that.
class LockGate extends StatelessWidget {
  final Widget child;
  const LockGate({super.key, required this.child});
  @override
  Widget build(BuildContext context) => ListenableBuilder(listenable: AppLock.I, builder: (_, _) {
    if (!AppLock.I.locked) return child;
    return Center(child: Column(mainAxisSize: MainAxisSize.min, children: [
      Icon(Icons.fingerprint, size: 64, color: NL.purple.withValues(alpha: 0.6)),
      const SizedBox(height: 12),
      const Text('Locked', style: TextStyle(fontSize: 17, fontWeight: FontWeight.w700)),
      const SizedBox(height: 4),
      const Text('Incoming calls still ring, and you can answer them.', style: TextStyle(color: NL.muted)),
      const SizedBox(height: 16),
      FilledButton(onPressed: AppLock.I.unlock, child: const Text('Unlock')),
    ]));
  });
}
