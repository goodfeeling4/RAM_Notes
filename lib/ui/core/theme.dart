import 'package:material_ui/material_ui.dart';

@immutable
class RamNotesPalette extends ThemeExtension<RamNotesPalette> {
  const RamNotesPalette({
    required this.background,
    required this.nowCard,
    required this.card,
    required this.cardMuted,
    required this.border,
    required this.textPrimary,
    required this.textSecondary,
    required this.accent,
    required this.accentSoft,
    required this.runwayTeal,
    required this.runwayAmber,
    required this.keeperTint,
    required this.studyTint,
  });

  final Color background;
  final Color nowCard;
  final Color card;
  final Color cardMuted;
  final Color border;
  final Color textPrimary;
  final Color textSecondary;
  final Color accent;
  final Color accentSoft;
  final Color runwayTeal;
  final Color runwayAmber;
  final Color keeperTint;
  final Color studyTint;

  static const RamNotesPalette light = RamNotesPalette(
    background: Color(0xFFF6F4EF),
    nowCard: Color(0xFFFFFDF9),
    card: Color(0xFFEFECE4),
    cardMuted: Color(0xFFE6E1D6),
    border: Color(0xFFDCD6C8),
    textPrimary: Color(0xFF1F2421),
    textSecondary: Color(0xFF636963),
    accent: Color(0xFFD96B27),
    accentSoft: Color(0xFFF8E6D9),
    runwayTeal: Color(0xFF2E7D6B),
    runwayAmber: Color(0xFFD9822B),
    keeperTint: Color(0xFF2B6F63),
    studyTint: Color(0xFFEBF0EA),
  );

  static const RamNotesPalette dark = RamNotesPalette(
    background: Color(0xFF151715),
    nowCard: Color(0xFF1E211E),
    card: Color(0xFF191C19),
    cardMuted: Color(0xFF242824),
    border: Color(0xFF303530),
    textPrimary: Color(0xFFEDEAE2),
    textSecondary: Color(0xFF9EA49C),
    accent: Color(0xFFE88B52),
    accentSoft: Color(0xFF33241B),
    runwayTeal: Color(0xFF58B09C),
    runwayAmber: Color(0xFFE5A44D),
    keeperTint: Color(0xFF65BAA7),
    studyTint: Color(0xFF1D241E),
  );

  @override
  RamNotesPalette copyWith({
    Color? background,
    Color? nowCard,
    Color? card,
    Color? cardMuted,
    Color? border,
    Color? textPrimary,
    Color? textSecondary,
    Color? accent,
    Color? accentSoft,
    Color? runwayTeal,
    Color? runwayAmber,
    Color? keeperTint,
    Color? studyTint,
  }) {
    return RamNotesPalette(
      background: background ?? this.background,
      nowCard: nowCard ?? this.nowCard,
      card: card ?? this.card,
      cardMuted: cardMuted ?? this.cardMuted,
      border: border ?? this.border,
      textPrimary: textPrimary ?? this.textPrimary,
      textSecondary: textSecondary ?? this.textSecondary,
      accent: accent ?? this.accent,
      accentSoft: accentSoft ?? this.accentSoft,
      runwayTeal: runwayTeal ?? this.runwayTeal,
      runwayAmber: runwayAmber ?? this.runwayAmber,
      keeperTint: keeperTint ?? this.keeperTint,
      studyTint: studyTint ?? this.studyTint,
    );
  }

  @override
  RamNotesPalette lerp(ThemeExtension<RamNotesPalette>? other, double t) {
    if (other is! RamNotesPalette) return this;
    return RamNotesPalette(
      background: Color.lerp(background, other.background, t)!,
      nowCard: Color.lerp(nowCard, other.nowCard, t)!,
      card: Color.lerp(card, other.card, t)!,
      cardMuted: Color.lerp(cardMuted, other.cardMuted, t)!,
      border: Color.lerp(border, other.border, t)!,
      textPrimary: Color.lerp(textPrimary, other.textPrimary, t)!,
      textSecondary: Color.lerp(textSecondary, other.textSecondary, t)!,
      accent: Color.lerp(accent, other.accent, t)!,
      accentSoft: Color.lerp(accentSoft, other.accentSoft, t)!,
      runwayTeal: Color.lerp(runwayTeal, other.runwayTeal, t)!,
      runwayAmber: Color.lerp(runwayAmber, other.runwayAmber, t)!,
      keeperTint: Color.lerp(keeperTint, other.keeperTint, t)!,
      studyTint: Color.lerp(studyTint, other.studyTint, t)!,
    );
  }
}

extension RamNotesThemeContext on BuildContext {
  RamNotesPalette get palette =>
      Theme.of(this).extension<RamNotesPalette>() ?? RamNotesPalette.light;
}

ThemeData buildRamNotesTheme(Brightness brightness) {
  final isDark = brightness == Brightness.dark;
  final palette = isDark ? RamNotesPalette.dark : RamNotesPalette.light;

  final colorScheme = ColorScheme(
    brightness: brightness,
    primary: palette.accent,
    onPrimary: isDark ? const Color(0xFF1A1410) : Colors.white,
    secondary: palette.runwayTeal,
    onSecondary: isDark ? const Color(0xFF0E1A17) : Colors.white,
    error: palette.runwayAmber,
    onError: Colors.white,
    surface: palette.nowCard,
    onSurface: palette.textPrimary,
  );

  return ThemeData(
    useMaterial3: true,
    brightness: brightness,
    colorScheme: colorScheme,
    scaffoldBackgroundColor: palette.background,
    extensions: <ThemeExtension<dynamic>>[palette],
    dividerColor: palette.border,
    inputDecorationTheme: InputDecorationTheme(
      filled: true,
      fillColor: palette.cardMuted,
      hintStyle: TextStyle(color: palette.textSecondary, fontSize: 14),
      contentPadding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      border: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: BorderSide(color: palette.border),
      ),
      enabledBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: BorderSide(color: palette.border),
      ),
      focusedBorder: OutlineInputBorder(
        borderRadius: BorderRadius.circular(14),
        borderSide: BorderSide(color: palette.accent, width: 1.5),
      ),
    ),
    snackBarTheme: SnackBarThemeData(
      behavior: SnackBarBehavior.floating,
      backgroundColor: palette.textPrimary,
      contentTextStyle: TextStyle(color: palette.background),
      shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(12)),
    ),
  );
}
