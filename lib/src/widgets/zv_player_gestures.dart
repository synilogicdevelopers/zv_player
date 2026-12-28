import 'package:flutter/material.dart';

import '../ui/zv_player_theme.dart';

/// Which half of the surface a double tap landed on.
enum SeekSide { backward, forward }

/// Tap and double-tap handling over the video surface.
///
/// A single tap toggles the controls; a double tap on either half seeks. The
/// seek indicator is drawn here rather than in the controls layer so it still
/// appears when the controls are hidden.
class ZvPlayerGestureLayer extends StatefulWidget {
  const ZvPlayerGestureLayer({
    super.key,
    required this.onTap,
    required this.onSeek,
    required this.seekStep,
    this.enabled = true,
    this.onVerticalDragUpdate,
    this.onPinch,
  });

  /// Two-finger pinch, YouTube-style: `true` when the fingers spread (zoom
  /// the picture to fill), `false` when they close (back to the original).
  /// No pinch handling at all when null.
  final ValueChanged<bool>? onPinch;

  final VoidCallback onTap;
  final void Function(SeekSide side) onSeek;
  final Duration seekStep;
  final bool enabled;

  /// Hook for brightness/volume drags. Left unwired by default: a vertical
  /// gesture that fights the host app's scrolling is worse than none, and
  /// screen brightness needs a platform capability the player does not own yet.
  final void Function(DragUpdateDetails details, bool isLeftSide)?
      onVerticalDragUpdate;

  @override
  State<ZvPlayerGestureLayer> createState() => _ZvPlayerGestureLayerState();
}

class _ZvPlayerGestureLayerState extends State<ZvPlayerGestureLayer>
    with SingleTickerProviderStateMixin {
  SeekSide? _indicatorSide;
  int _accumulatedSeconds = 0;

  /// The furthest a two-finger gesture has spread or closed, so one pinch is
  /// one decision however much the fingers wander before lifting.
  double _pinchScale = 1;
  bool _pinching = false;

  /// How far fingers must spread or close before it counts, so a resting
  /// second finger is not a zoom.
  static const double _pinchThreshold = 0.12;

  void _onScaleStart(ScaleStartDetails details) {
    _pinching = details.pointerCount >= 2;
    _pinchScale = 1;
  }

  void _onScaleUpdate(ScaleUpdateDetails details) {
    if (details.pointerCount < 2) return;
    _pinching = true;
    final double scale = details.scale;
    if ((scale - 1).abs() > (_pinchScale - 1).abs()) _pinchScale = scale;
  }

  void _onScaleEnd(ScaleEndDetails details) {
    if (!_pinching) return;
    _pinching = false;
    final double scale = _pinchScale;
    _pinchScale = 1;
    if (scale > 1 + _pinchThreshold) {
      widget.onPinch?.call(true);
    } else if (scale < 1 - _pinchThreshold) {
      widget.onPinch?.call(false);
    }
  }

  /// Created eagerly on purpose. As a lazy `late final` it would be built by
  /// the first read - which, if the viewer never double-tapped, is the read
  /// inside dispose(), and constructing a ticker against a deactivated element
  /// throws.
  late final AnimationController _indicatorController;

  @override
  void initState() {
    super.initState();
    _indicatorController = AnimationController(
      vsync: this,
      duration: const Duration(milliseconds: 600),
    );
  }

  @override
  void dispose() {
    _indicatorController.dispose();
    super.dispose();
  }

  void _handleDoubleTap(SeekSide side) {
    if (!widget.enabled) return;
    widget.onSeek(side);
    setState(() {
      // Repeated taps on the same side accumulate, the way viewers expect.
      _accumulatedSeconds = _indicatorSide == side
          ? _accumulatedSeconds + widget.seekStep.inSeconds
          : widget.seekStep.inSeconds;
      _indicatorSide = side;
    });
    _indicatorController.forward(from: 0).then((_) {
      if (mounted && _indicatorController.status == AnimationStatus.completed) {
        setState(() {
          _indicatorSide = null;
          _accumulatedSeconds = 0;
        });
      }
    });
  }

  @override
  Widget build(BuildContext context) {
    final Widget halves = Row(
      children: <Widget>[
        Expanded(child: _half(SeekSide.backward)),
        Expanded(child: _half(SeekSide.forward)),
      ],
    );
    if (widget.onPinch == null) return halves;
    // Over both halves, so a pinch whose fingers land on either side of the
    // middle is still one gesture.
    return GestureDetector(
      behavior: HitTestBehavior.translucent,
      onScaleStart: _onScaleStart,
      onScaleUpdate: _onScaleUpdate,
      onScaleEnd: _onScaleEnd,
      child: halves,
    );
  }

  Widget _half(SeekSide side) {
    return GestureDetector(
      behavior: HitTestBehavior.opaque,
      onTap: widget.onTap,
      onDoubleTap: () => _handleDoubleTap(side),
      onVerticalDragUpdate: widget.onVerticalDragUpdate == null
          ? null
          : (DragUpdateDetails details) => widget.onVerticalDragUpdate!(
                details,
                side == SeekSide.backward,
              ),
      child: _indicatorSide == side
          ? _SeekIndicator(
              side: side,
              seconds: _accumulatedSeconds,
              animation: _indicatorController,
            )
          : const SizedBox.expand(),
    );
  }
}

class _SeekIndicator extends StatelessWidget {
  const _SeekIndicator({
    required this.side,
    required this.seconds,
    required this.animation,
  });

  final SeekSide side;
  final int seconds;
  final Animation<double> animation;

  @override
  Widget build(BuildContext context) {
    final ZvPlayerTheme theme = ZvPlayerTheme.of(context);
    final bool forward = side == SeekSide.forward;

    return AnimatedBuilder(
      animation: animation,
      builder: (BuildContext context, Widget? child) {
        // Fade in fast, linger, fade out - no lingering chrome.
        final double opacity = animation.value < 0.25
            ? animation.value / 0.25
            : (1 - ((animation.value - 0.25) / 0.75)).clamp(0.0, 1.0);
        return Opacity(
          opacity: opacity,
          child: DecoratedBox(
            decoration: BoxDecoration(
              gradient: RadialGradient(
                center: forward ? Alignment.centerRight : Alignment.centerLeft,
                radius: 1.1,
                colors: <Color>[
                  Colors.white.withValues(alpha: 0.16),
                  Colors.transparent,
                ],
              ),
            ),
            child: child,
          ),
        );
      },
      child: Center(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: <Widget>[
            Icon(
              forward ? Icons.fast_forward_rounded : Icons.fast_rewind_rounded,
              color: theme.onSurface,
              size: 34,
            ),
            const SizedBox(height: 6),
            Text(
              // Signed and unit-less, the way every OTT player labels it:
              // "+10" on the right, "-10" on the left, accumulating while the
              // taps keep coming.
              '${forward ? '+' : '-'}$seconds',
              style: TextStyle(
                color: theme.onSurface,
                fontSize: 14,
                fontWeight: FontWeight.w600,
                fontFeatures: const <FontFeature>[
                  FontFeature.tabularFigures(),
                ],
              ),
            ),
          ],
        ),
      ),
    );
  }
}
