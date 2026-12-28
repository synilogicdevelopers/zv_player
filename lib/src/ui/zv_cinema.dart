import 'dart:ui' as ui;

import 'package:flutter/material.dart';

import '../models/storyboard.dart';

/// Sizes the video surface to the picture itself while cinema mode is on, so
/// the letterbox becomes free space the ambient glow can light.
///
/// The widget tree is identical whether [enabled] is on or off - only the
/// numbers change. That is deliberate: the surface is usually a platform view,
/// and a change of tree shape around it would tear it down and rebuild it.
class ZvCinemaFrame extends StatelessWidget {
  const ZvCinemaFrame({
    super.key,
    required this.enabled,
    required this.aspectRatio,
    required this.child,
  });

  final bool enabled;

  /// Width over height of the picture; ignored unless [enabled].
  final double aspectRatio;
  final Widget child;

  @override
  Widget build(BuildContext context) {
    return LayoutBuilder(
      builder: (BuildContext context, BoxConstraints constraints) {
        final Size box = constraints.biggest;
        Size size = box;
        if (enabled && aspectRatio > 0 && box.isFinite && !box.isEmpty) {
          size = box.width / box.height > aspectRatio
              ? Size(box.height * aspectRatio, box.height)
              : Size(box.width, box.width / aspectRatio);
        }
        return Center(
          child: SizedBox(width: size.width, height: size.height, child: child),
        );
      },
    );
  }

  /// Whether lighting the letterbox is worth it: the picture's shape has to
  /// differ from the screen's by enough to leave bars to light.
  static bool hasLetterbox(Size box, double aspectRatio) {
    if (box.isEmpty || !box.isFinite || aspectRatio <= 0) return false;
    final double boxAspect = box.width / box.height;
    return (boxAspect - aspectRatio).abs() / boxAspect > 0.04;
  }
}

/// Cinema mode's ambient light: the current scene, blurred far past
/// recognition, glowing in the space around the picture - the way YouTube's
/// ambient mode does it.
///
/// It is drawn from the storyboard the seek preview already uses, so it costs
/// no decoding and no extra network beyond sheets the player fetches anyway.
/// It changes once per storyboard tile, cross-fading between them, and repaints
/// on its own layer so the controls above it are never redrawn for it.
class ZvAmbientGlow extends StatelessWidget {
  const ZvAmbientGlow({
    super.key,
    required this.enabled,
    required this.storyboard,
    required this.position,
  });

  final bool enabled;
  final StoryboardMetadata? storyboard;
  final Duration position;

  @override
  Widget build(BuildContext context) {
    final StoryboardMetadata? board = storyboard;
    final StoryboardFrame? frame =
        enabled && board != null ? board.frameAt(position) : null;
    return IgnorePointer(
      child: RepaintBoundary(
        child: AnimatedOpacity(
          opacity: frame == null ? 0 : 1,
          duration: const Duration(milliseconds: 400),
          child: frame == null || board == null
              ? const SizedBox.expand()
              : AnimatedSwitcher(
                  duration: const Duration(milliseconds: 600),
                  layoutBuilder: (Widget? current, List<Widget> previous) =>
                      Stack(
                    fit: StackFit.expand,
                    children: <Widget>[
                      ...previous,
                      if (current != null) current
                    ],
                  ),
                  child: _GlowTile(
                    key: ValueKey<String>('zv-ambient-${frame.index}'),
                    board: board,
                    frame: frame,
                  ),
                ),
        ),
      ),
    );
  }
}

class _GlowTile extends StatelessWidget {
  const _GlowTile({super.key, required this.board, required this.frame});

  final StoryboardMetadata board;
  final StoryboardFrame frame;

  @override
  Widget build(BuildContext context) {
    final double w = board.thumbnailWidth.toDouble();
    final double h = board.thumbnailHeight.toDouble();
    return Stack(
      fit: StackFit.expand,
      children: <Widget>[
        // The tile at its own small size, blurred there, then scaled up to
        // cover the screen: the blur works on a few thousand pixels, not on
        // the whole display.
        // Saturated and brightened a touch so the spill reads as the film's
        // colour, not as grey bars.
        ColorFiltered(
          colorFilter: const ColorFilter.matrix(<double>[
            1.45, -0.3, -0.15, 0, 12, //
            -0.15, 1.4, -0.25, 0, 12, //
            -0.15, -0.3, 1.45, 0, 12, //
            0, 0, 0, 1, 0,
          ]),
          child: FittedBox(
            fit: BoxFit.cover,
            clipBehavior: Clip.hardEdge,
            child: ImageFiltered(
              imageFilter: ui.ImageFilter.blur(
                  sigmaX: 14, sigmaY: 14, tileMode: TileMode.clamp),
              child: SizedBox(
                width: w,
                height: h,
                child: ClipRect(
                  child: Stack(
                    children: <Widget>[
                      Positioned(
                        left: -frame.source.left,
                        top: -frame.source.top,
                        width: board.columns * w,
                        height: board.rows * h,
                        child: Image.network(
                          frame.url,
                          fit: BoxFit.fill,
                          gaplessPlayback: true,
                          filterQuality: FilterQuality.low,
                          errorBuilder: (_, __, ___) => const SizedBox.shrink(),
                        ),
                      ),
                    ],
                  ),
                ),
              ),
            ),
          ),
        ),
        // Light, not a second picture: dimmed, and fading to black at the
        // screen's edges so it reads as spill from the video.
        const DecoratedBox(
          decoration: BoxDecoration(
            gradient: RadialGradient(
              radius: 1.25,
              colors: <Color>[Color(0x00000000), Color(0x73000000)],
            ),
          ),
        ),
      ],
    );
  }
}
