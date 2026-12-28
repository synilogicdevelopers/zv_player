import 'package:flutter/material.dart';

/// Captions drawn by Flutter: they sit above the transport bar while the
/// controls are up, and the viewer can drag them up or down. The chosen
/// offset is kept for the rest of the session.
class ZvCaptionOverlay extends StatefulWidget {
  const ZvCaptionOverlay({
    super.key,
    required this.text,
    required this.controlsVisible,
    required this.compact,
  });

  final String text;

  /// True while the controls (and their progress bar) are on screen.
  final bool controlsVisible;

  /// A small inline player: smaller text and a lower lift.
  final bool compact;

  @override
  State<ZvCaptionOverlay> createState() => _ZvCaptionOverlayState();
}

class _ZvCaptionOverlayState extends State<ZvCaptionOverlay> {
  /// Shared across players, like the website's saved offset.
  static double _savedLift = 0;
  double _lift = _savedLift;

  @override
  Widget build(BuildContext context) {
    if (widget.text.trim().isEmpty) return const SizedBox.shrink();
    return LayoutBuilder(builder: (context, box) {
      final double base = widget.controlsVisible
          ? (widget.compact ? 58 : 104)
          : box.maxHeight * (widget.compact ? 0.05 : 0.07);
      final double maxLift = (box.maxHeight * 0.6).clamp(0, 400).toDouble();
      final double lift = _lift.clamp(-base + 4, maxLift).toDouble();
      final double fontSize = widget.compact ? 13 : 17;
      return Stack(children: [
        AnimatedPositioned(
          duration: const Duration(milliseconds: 180),
          curve: Curves.easeOut,
          left: 24,
          right: 24,
          bottom: base + lift,
          child: Center(
            child: GestureDetector(
              behavior: HitTestBehavior.opaque,
              onTap: () {}, // keep taps on captions from toggling controls
              onVerticalDragUpdate: (d) => setState(() => _lift =
                  (_lift - d.delta.dy).clamp(-base + 4, maxLift).toDouble()),
              onVerticalDragEnd: (_) => _savedLift = _lift,
              child: Container(
                padding:
                    const EdgeInsets.symmetric(horizontal: 10, vertical: 4),
                decoration: BoxDecoration(
                  color: const Color(0xA6000000),
                  borderRadius: BorderRadius.circular(6),
                ),
                child: Text(
                  widget.text,
                  textAlign: TextAlign.center,
                  style: TextStyle(
                    color: Colors.white,
                    fontSize: fontSize,
                    height: 1.3,
                    fontWeight: FontWeight.w600,
                    shadows: const [
                      Shadow(blurRadius: 3, color: Colors.black),
                    ],
                  ),
                ),
              ),
            ),
          ),
        ),
      ]);
    });
  }
}
