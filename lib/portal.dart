import 'dart:convert';
import 'dart:io';
import 'package:device_info_plus/device_info_plus.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:http/http.dart' as http;
import 'package:path_provider/path_provider.dart';

/// NovaLink Voice portal API (voice.novalinkvoice.com). The app signs in with
/// the user's portal email/password; the portal hands back the SIP line(s)
/// assigned to that user. This phone also gets its own token, kept in the Keystore, which
/// renews the 24 h session without the password or a 2FA code. An admin can sign one
/// phone out from the portal, and a password change signs out all of them.
class Portal {
  Portal._();
  static final Portal I = Portal._();
  static const base = String.fromEnvironment('PORTAL_API', defaultValue: 'https://voice.novalinkvoice.com/api');
  final _store = const FlutterSecureStorage(aOptions: AndroidOptions(encryptedSharedPreferences: true, resetOnError: true));

  /// True once the portal says this phone was signed out. Calls may still work, but
  /// contacts, voicemail and queues need a fresh sign-in.
  final needsSignIn = ValueNotifier<bool>(false);

  Future<String?> get token => _store.read(key: 'portal_token');

  /// Throws [PortalError]. `mfaRequired` is set when the account needs a code.
  Future<void> signIn(String email, String password, {String? otp}) async {
    final r = await http.post(Uri.parse('$base/auth/login'),
        headers: {'Content-Type': 'application/x-www-form-urlencoded'},
        body: {'username': email.trim(), 'password': password, if (otp != null && otp.isNotEmpty) 'otp': otp.trim(),
          'device_name': await _deviceName()},
    ).timeout(const Duration(seconds: 20));
    if (r.statusCode != 200) {
      final msg = _detail(r);
      throw PortalError(msg, mfaRequired: msg.toLowerCase().contains('mfa'), status: r.statusCode);
    }
    await _save(jsonDecode(r.body) as Map, password);
    await _store.write(key: 'portal_email', value: email.trim());
    needsSignIn.value = false;
  }

  Future<void> _save(Map d, String password) async {
    await _store.write(key: 'portal_token', value: d['access_token'] as String);
    final dt = d['device_token'] as String?;
    if (dt != null) {
      await _store.write(key: 'device_token', value: dt);
      await _store.delete(key: 'portal_password');
    } else {
      // A portal from before phone tokens: renewing still needs the password.
      await _store.write(key: 'portal_password', value: password);
    }
  }

  Future<String> _deviceName() async {
    try {
      final i = DeviceInfoPlugin();
      if (Platform.isAndroid) { final a = await i.androidInfo; return '${a.manufacturer} ${a.model}'; }
      if (Platform.isIOS) return (await i.iosInfo).modelName;
    } catch (_) {}
    return 'Phone';
  }

  Future<void> signOut() async { await _store.deleteAll(); needsSignIn.value = false; }

  Future<String?> get email => _store.read(key: 'portal_email');

  Future<String?>? _renewing;
  /// Several screens can hit an expired session at once; they share one renewal.
  Future<String?> _reauth() => _renewing ??= _renew().whenComplete(() => _renewing = null);

  /// A fresh session token, or null if we can't get one right now.
  Future<String?> _renew() async {
    final dt = await _store.read(key: 'device_token');
    if (dt != null) {
      try {
        final r = await http.post(Uri.parse('$base/auth/device/renew'),
            headers: {'Content-Type': 'application/json'},
            body: jsonEncode({'device_token': dt})).timeout(const Duration(seconds: 20));
        if (r.statusCode == 401) needsSignIn.value = true;
        if (r.statusCode != 200) return null;
        final t = jsonDecode(r.body)['access_token'] as String;
        await _store.write(key: 'portal_token', value: t);
        return t;
      } catch (_) { return null; }
    }
    // Signed in with an older version of the app: swap the saved password for a phone token.
    final e = await email;
    final p = await _store.read(key: 'portal_password');
    if (e == null || p == null) return null;
    try {
      final r = await http.post(Uri.parse('$base/auth/login'),
          headers: {'Content-Type': 'application/x-www-form-urlencoded'},
          body: {'username': e, 'password': p, 'device_name': await _deviceName()})
          .timeout(const Duration(seconds: 20));
      if (r.statusCode == 401) needsSignIn.value = true;
      if (r.statusCode != 200) return null;
      final d = jsonDecode(r.body) as Map;
      await _save(d, p);
      return d['access_token'] as String;
    } catch (_) { return null; }
  }

  /// Runs an authenticated request, transparently renewing an expired session
  /// once and retrying. Keeps the user signed in across token expiry.
  Future<http.Response> _authed(Future<http.Response> Function(String token) send) async {
    var t = await token ?? await _reauth();
    if (t == null) throw PortalError('Signed out', status: 401);
    var r = await send(t);
    if (r.statusCode == 401) {
      final nt = await _reauth();
      if (nt != null) r = await send(nt);
    }
    return r;
  }

  Future<dynamic> _get(String path) async {
    final r = await _authed((t) => http.get(Uri.parse('$base$path'), headers: {'Authorization': 'Bearer $t'})
        .timeout(const Duration(seconds: 20)));
    if (r.statusCode != 200) throw PortalError(_detail(r), status: r.statusCode);
    return jsonDecode(r.body);
  }

  Future<Map<String, dynamic>> profile() async => Map<String, dynamic>.from(await _get('/me/mobile') as Map);

  Future<List<Map<String, dynamic>>> directory() async =>
      (await _get('/me/directory') as List).map((e) => Map<String, dynamic>.from(e as Map)).toList();

  /// The signed-in user's lines that answer a call center queue. Empty hides the button.
  Future<List<Map<String, dynamic>>> queueLines() async =>
      (await _get('/me/queue-status') as List).map((e) => Map<String, dynamic>.from(e as Map)).toList();

  Future<void> setQueueLine(String extension, String sipDomain, bool available) async {
    final r = await _authed((t) => http.put(Uri.parse('$base/me/queue-status'),
        headers: {'Authorization': 'Bearer $t', 'Content-Type': 'application/json'},
        body: jsonEncode({'extension': extension, 'sip_domain': sipDomain, 'available': available}),
    ).timeout(const Duration(seconds: 20)));
    if (r.statusCode != 200) throw PortalError(_detail(r), status: r.statusCode);
  }

  Future<List<Map<String, dynamic>>> voicemails() async =>
      (await _get('/me/voicemails') as List).map((e) => Map<String, dynamic>.from(e as Map)).toList();

  /// Downloads a voicemail to a temp file and returns its path.
  Future<String> voicemailFile(String id) async {
    final r = await _authed((t) => http.get(Uri.parse('$base/voicemails/$id/audio'),
        headers: {'Authorization': 'Bearer $t'}).timeout(const Duration(seconds: 30)));
    if (r.statusCode != 200) throw PortalError(_detail(r), status: r.statusCode);
    final dir = await getTemporaryDirectory();
    final f = File('${dir.path}/vm-$id.wav');
    await f.writeAsBytes(r.bodyBytes);
    return f.path;
  }

  Future<void> markRead(String id) async {
    await _authed((t) => http.post(Uri.parse('$base/voicemails/$id/read'), headers: {'Authorization': 'Bearer $t'}));
  }

  Future<void> deleteVoicemail(String id) async {
    final r = await _authed((t) => http.delete(Uri.parse('$base/voicemails/$id'), headers: {'Authorization': 'Bearer $t'}));
    if (r.statusCode >= 300) throw PortalError(_detail(r), status: r.statusCode);
  }

  String _detail(http.Response r) {
    try {
      final d = jsonDecode(r.body)['detail'];
      if (d is String) return d;
      if (d is List && d.isNotEmpty) return (d.first['msg'] ?? 'Request failed').toString();
    } catch (_) {}
    return 'Request failed (${r.statusCode})';
  }
}

class PortalError implements Exception {
  final String message;
  final bool mfaRequired;
  final int status;
  PortalError(this.message, {this.mfaRequired = false, this.status = 0});
  @override
  String toString() => message;
}
