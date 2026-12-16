import 'package:material_ui/material_ui.dart';

import '../theme.dart';

/// Shared calm tactile card container with optional Day 3-5 visual dimming.
class SurfaceCard extends StatelessWidget {
  const SurfaceCard({
    super.key,
    required this.child,
    this.backgroundColor,
    this.borderColor,
    this.padding = const EdgeInsets.all(16),
    this.opacity = 1.0,
  });

  final Widget child;
  final Color? backgroundColor;
  final Color? borderColor;
  final EdgeInsetsGeometry padding;
  final double opacity;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    return AnimatedOpacity(
      opacity: opacity,
      duration: const Duration(milliseconds: 220),
      child: Container(
        decoration: BoxDecoration(
          color: backgroundColor ?? palette.card,
          borderRadius: BorderRadius.circular(18),
          border: Border.all(color: borderColor ?? palette.border),
        ),
        padding: padding,
        child: child,
      ),
    );
  }
}
