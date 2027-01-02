import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:novalink_voice/phone.dart';
import 'package:novalink_voice/screens/call_screen.dart';

/// The call screen must always go away when the call does. It used to stay up as a blank
/// purple page when the far end hung up while this phone's screen was off: no frame was
/// drawn for the "ended" state, so PopScope still blocked the one and only pop.
void main() {
  const channel = 'novalink/linphone/events';
  const codec = StandardMethodCodec();
  Future<void> send(WidgetTester t, Map<String, Object?> m) => t.binding.defaultBinaryMessenger
      .handlePlatformMessage(channel, codec.encodeSuccessEnvelope(m), (_) {});
  Map<String, Object?> call(String s) => {'type': 'call', 'state': s, 'remote': '9795550100', 'name': 'Pat'};

  final results = <String>[];

  // One test, not three: PhoneState is a singleton, and its timers stay in the fake clock
  // of whichever test touched it first.
  testWidgets('call screen closes however the call ends', (t) async {
    for (final c in ['novalink/linphone', channel]) {
      t.binding.defaultBinaryMessenger.setMockMethodCallHandler(MethodChannel(c), (_) async => null);
    }
    PhoneState.I;
    await t.pump();
    final nav = GlobalKey<NavigatorState>();
    await t.pumpWidget(MaterialApp(navigatorKey: nav, home: const Scaffold(body: Text('HOME'))));
    Future<void> frames() async { for (var i = 0; i < 10; i++) { await t.pump(const Duration(milliseconds: 100)); } }

    Future<void> scenario(String name, Future<void> Function() end) async {
      await send(t, call('StreamsRunning'));
      nav.currentState!.push(MaterialPageRoute<void>(builder: (_) => const CallScreen(), fullscreenDialog: true));
      await frames();
      expect(find.byType(CallScreen), findsOneWidget, reason: name);
      await end();
      await frames();
      final ok = PhoneState.I.call == null && find.byType(CallScreen).evaluate().isEmpty
          && find.text('HOME').evaluate().length == 1 && find.text('Transfer call').evaluate().isEmpty;
      results.add('${ok ? "ok" : "STUCK"}: $name');
      nav.currentState!.popUntil((r) => r.isFirst);   // clean up for the next one
      await frames();
    }

    await scenario('far end hangs up, screen on', () async {
      await send(t, call('End'));
      await t.pump();
      await t.pump(const Duration(milliseconds: 1300));
    });
    await scenario('far end hangs up, screen off (no frames drawn)', () async {
      await send(t, call('End'));
      await t.binding.delayed(const Duration(milliseconds: 1300));
    });
    await scenario('far end hangs up with the transfer box open', () async {
      await t.tap(find.byIcon(Icons.phone_forwarded));
      await frames();
      expect(find.text('Transfer call'), findsOneWidget);
      await send(t, call('End'));
      await t.pump();
      await t.pump(const Duration(milliseconds: 1300));
    });
    debugPrint(results.join('\n'));
    expect(results.where((r) => r.startsWith('STUCK')), isEmpty);
  });
}
