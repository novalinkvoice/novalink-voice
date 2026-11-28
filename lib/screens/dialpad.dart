import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import '../address_book.dart';
import '../phone.dart';
import '../theme.dart';

const _keys = [
  ['1', ''], ['2', 'ABC'], ['3', 'DEF'],
  ['4', 'GHI'], ['5', 'JKL'], ['6', 'MNO'],
  ['7', 'PQRS'], ['8', 'TUV'], ['9', 'WXYZ'],
  ['*', ''], ['0', '+'], ['#', ''],
];

/// 12-key grid. Used for dialling (with a number display) and in-call DTMF.
class KeyGrid extends StatelessWidget {
  final void Function(String) onKey;
  final bool dark;
  const KeyGrid({super.key, required this.onKey, this.dark = false});

  @override
  Widget build(BuildContext context) {
    final fg = dark ? Colors.white : NL.ink;
    return GridView.count(
      crossAxisCount: 3, shrinkWrap: true, physics: const NeverScrollableScrollPhysics(),
      mainAxisSpacing: 14, crossAxisSpacing: 26, childAspectRatio: 1.25,
      padding: const EdgeInsets.symmetric(horizontal: 36),
      children: [
        for (final k in _keys)
          Material(
            color: dark ? Colors.white.withValues(alpha: 0.12) : NL.purple.withValues(alpha: 0.07),
            shape: const CircleBorder(),
            child: InkWell(
              customBorder: const CircleBorder(),
              onTap: () => onKey(k[0]),
              onLongPress: k[0] == '0' ? () => onKey('+') : null,
              child: Column(mainAxisAlignment: MainAxisAlignment.center, children: [
                Text(k[0], style: TextStyle(fontSize: 28, fontWeight: FontWeight.w500, color: fg)),
                if (k[1].isNotEmpty)
                  Text(k[1], style: TextStyle(fontSize: 10, letterSpacing: 1.5,
                      color: dark ? Colors.white60 : NL.muted)),
              ]),
            ),
          ),
      ],
    );
  }
}

/// Bottom-sheet dialer. Returns the number to call (or null).
class DialpadSheet extends StatefulWidget {
  final bool registered;
  const DialpadSheet({super.key, required this.registered});
  @override
  State<DialpadSheet> createState() => _DialpadSheetState();
}

class _DialpadSheetState extends State<DialpadSheet> {
  String _num = '';

  /// Keep what a dial pad can dial: digits, * and #, and a leading +.
  /// "+1 (903) 328-0156", "903.328.0156" and "tel:9033280156" all paste cleanly.
  static String _dialable(String raw) {
    final t = raw.trim().replaceFirst(RegExp(r'^tel:', caseSensitive: false), '');
    final digits = t.replaceAll(RegExp(r'[^0-9*#]'), '');
    return t.startsWith('+') && digits.isNotEmpty ? '+$digits' : digits;
  }

  Future<void> _paste() async {
    final clip = await Clipboard.getData(Clipboard.kTextPlain);
    final n = _dialable(clip?.text ?? '');
    if (!mounted) return;
    if (n.isEmpty) {
      ScaffoldMessenger.maybeOf(context)?.showSnackBar(
          const SnackBar(content: Text('No phone number on the clipboard')));
      return;
    }
    HapticFeedback.selectionClick();
    setState(() => _num = n);
  }

  @override
  Widget build(BuildContext context) {
    return SafeArea(child: Padding(
      padding: const EdgeInsets.only(top: 8, bottom: 16),
      child: Column(mainAxisSize: MainAxisSize.min, children: [
        Container(width: 40, height: 4, decoration: BoxDecoration(color: NL.line, borderRadius: BorderRadius.circular(2))),
        Padding(
          padding: const EdgeInsets.fromLTRB(24, 18, 12, 12),
          child: Row(children: [
            const SizedBox(width: 48),
            // Long-press the number to paste, like the phone's own dialer.
            Expanded(child: GestureDetector(
              behavior: HitTestBehavior.opaque,
              onLongPress: _paste,
              child: _num.isEmpty
                  ? Column(mainAxisSize: MainAxisSize.min, children: [
                      const Text('Enter a number', textAlign: TextAlign.center,
                          style: TextStyle(fontSize: 18, fontWeight: FontWeight.w500, color: NL.muted)),
                      TextButton.icon(onPressed: _paste,
                          icon: const Icon(Icons.content_paste, size: 18), label: const Text('Paste')),
                    ])
                  : Text(fmtNumber(_num),
                      textAlign: TextAlign.center, maxLines: 1, overflow: TextOverflow.ellipsis,
                      style: const TextStyle(fontSize: 30, fontWeight: FontWeight.w500, color: NL.ink)),
            )),
            SizedBox(width: 48, child: _num.isEmpty ? null : IconButton(
                icon: const Icon(Icons.backspace_outlined, color: NL.muted),
                onPressed: () => setState(() => _num = _num.substring(0, _num.length - 1)),
                onLongPress: () => setState(() => _num = ''))),
          ]),
        ),
        KeyGrid(onKey: (k) => setState(() => _num += k)),
        const SizedBox(height: 18),
        Row(mainAxisAlignment: MainAxisAlignment.center, children: [
        SizedBox(width: 72, child: IconButton(
          tooltip: 'Contacts', iconSize: 30,
          icon: const Icon(Icons.contacts_outlined, color: NL.purple),
          onPressed: () async {
            final n = await AddressBook.pickFromSystem(context);
            if (n != null && mounted) setState(() => _num = n);
          })),
        const SizedBox(width: 24),
        SizedBox(width: 72, height: 72, child: FloatingActionButton(
          heroTag: 'dial',
          backgroundColor: widget.registered || PhoneState.isEmergency(_num) ? NL.green : NL.muted,
          shape: const CircleBorder(),
          // 911 always dials (it goes to the phone's own dialer, no registration needed).
          onPressed: _num.isEmpty || !(widget.registered || PhoneState.isEmergency(_num))
              ? null : () => Navigator.pop(context, _num),
          child: const Icon(Icons.call, size: 32))),
        const SizedBox(width: 96),
        ]),
        if (!widget.registered) const Padding(padding: EdgeInsets.only(top: 10),
            child: Text('Connecting to NovaLink Voice…', style: TextStyle(color: NL.muted))),
      ]),
    ));
  }
}
