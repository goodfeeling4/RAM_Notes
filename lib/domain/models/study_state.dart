/// 1-Card Synthesis capped at 3-5 short lines to force recall compression.
class SynthesisCard {
  const SynthesisCard({
    required this.id,
    required this.topic,
    required this.lines,
    required this.updatedAtMs,
  });

  static const int maxLines = 5;

  factory SynthesisCard.empty(DateTime now) {
    return SynthesisCard(
      id: 'synthesis_active',
      topic: '',
      lines: const <String>[],
      updatedAtMs: now.millisecondsSinceEpoch,
    );
  }

  final String id;
  final String topic;
  final List<String> lines;
  final int updatedAtMs;

  bool get isEmpty => topic.trim().isEmpty && lines.isEmpty;

  SynthesisCard copyWith({
    String? id,
    String? topic,
    List<String>? lines,
    int? updatedAtMs,
  }) {
    final cleaned = (lines ?? this.lines)
        .map((l) => l.trim())
        .where((l) => l.isNotEmpty)
        .take(maxLines)
        .toList();
    return SynthesisCard(
      id: id ?? this.id,
      topic: topic ?? this.topic,
      lines: List<String>.unmodifiable(cleaned),
      updatedAtMs: updatedAtMs ?? this.updatedAtMs,
    );
  }

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'id': id,
      'topic': topic,
      'lines': lines.take(maxLines).toList(),
      'updatedAtMs': updatedAtMs,
    };
  }

  factory SynthesisCard.fromJson(Map<String, dynamic> json) {
    final rawLines = json['lines'] as List<dynamic>? ?? const <dynamic>[];
    final parsed = rawLines
        .whereType<String>()
        .map((l) => l.trim())
        .where((l) => l.isNotEmpty)
        .take(maxLines)
        .toList();
    return SynthesisCard(
      id: json['id'] as String? ?? 'synthesis_active',
      topic: json['topic'] as String? ?? '',
      lines: List<String>.unmodifiable(parsed),
      updatedAtMs: (json['updatedAtMs'] as num?)?.toInt() ?? 0,
    );
  }
}

/// Micro active-recall prompt with tap-to-reveal answer (max 2 prompts active).
class RecallPrompt {
  const RecallPrompt({
    required this.id,
    required this.question,
    required this.answer,
    required this.updatedAtMs,
  });

  final String id;
  final String question;
  final String answer;
  final int updatedAtMs;

  RecallPrompt copyWith({
    String? id,
    String? question,
    String? answer,
    int? updatedAtMs,
  }) {
    return RecallPrompt(
      id: id ?? this.id,
      question: question ?? this.question,
      answer: answer ?? this.answer,
      updatedAtMs: updatedAtMs ?? this.updatedAtMs,
    );
  }

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'id': id,
      'question': question,
      'answer': answer,
      'updatedAtMs': updatedAtMs,
    };
  }

  factory RecallPrompt.fromJson(Map<String, dynamic> json) {
    return RecallPrompt(
      id: json['id'] as String? ?? '',
      question: json['question'] as String? ?? '',
      answer: json['answer'] as String? ?? '',
      updatedAtMs: (json['updatedAtMs'] as num?)?.toInt() ?? 0,
    );
  }
}

/// Study mode container holding 1-Card Synthesis and up to 2 Active Recall prompts.
class StudyState {
  const StudyState({
    required this.synthesis,
    required this.recallPrompts,
  });

  static const int maxRecallPrompts = 2;

  factory StudyState.initial(DateTime now) {
    return StudyState(
      synthesis: SynthesisCard.empty(now),
      recallPrompts: const <RecallPrompt>[],
    );
  }

  final SynthesisCard synthesis;
  final List<RecallPrompt> recallPrompts;

  StudyState copyWith({
    SynthesisCard? synthesis,
    List<RecallPrompt>? recallPrompts,
  }) {
    return StudyState(
      synthesis: synthesis ?? this.synthesis,
      recallPrompts: List<RecallPrompt>.unmodifiable(
        (recallPrompts ?? this.recallPrompts).take(maxRecallPrompts).toList(),
      ),
    );
  }

  Map<String, dynamic> toJson() {
    return <String, dynamic>{
      'synthesis': synthesis.toJson(),
      'recallPrompts':
          recallPrompts.take(maxRecallPrompts).map((p) => p.toJson()).toList(),
    };
  }

  factory StudyState.fromJson(Map<String, dynamic> json, DateTime now) {
    final synthJson = json['synthesis'] as Map<String, dynamic>?;
    final rawPrompts =
        json['recallPrompts'] as List<dynamic>? ?? const <dynamic>[];
    return StudyState(
      synthesis: synthJson != null
          ? SynthesisCard.fromJson(synthJson)
          : SynthesisCard.empty(now),
      recallPrompts: List<RecallPrompt>.unmodifiable(
        rawPrompts
            .whereType<Map<String, dynamic>>()
            .take(maxRecallPrompts)
            .map(RecallPrompt.fromJson)
            .toList(),
      ),
    );
  }
}
