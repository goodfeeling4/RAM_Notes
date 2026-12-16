import 'package:material_ui/material_ui.dart';
import 'package:flutter/services.dart';

import '../../../../domain/models/capture_item.dart';
import '../../../core/theme.dart';
import '../../../core/widgets/surface_card.dart';
import '../../home/view_models/ram_notes_view_model.dart';

/// Search-only Clean Archive (Keepers) with opt-in Cold Buffer (Days 6-30) recovery.
/// Deliberately shows no browsing wall of old cards when query is empty.
class SearchKeepersSheet extends StatefulWidget {
  const SearchKeepersSheet({
    super.key,
    required this.viewModel,
    required this.onShowToast,
  });

  final RamNotesViewModel viewModel;
  final ValueChanged<String> onShowToast;

  @override
  State<SearchKeepersSheet> createState() => _SearchKeepersSheetState();
}

class _SearchKeepersSheetState extends State<SearchKeepersSheet> {
  final TextEditingController _queryController = TextEditingController();
  bool _includeColdBuffer = false;

  @override
  void dispose() {
    _queryController.dispose();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    return ListenableBuilder(
      listenable: widget.viewModel,
      builder: (context, _) {
        final query = _queryController.text;
        final keepers = widget.viewModel.searchKeepers(query);
        final coldMatches = _includeColdBuffer
            ? widget.viewModel.searchColdBuffer(query)
            : const <CaptureItem>[];
        final totalKeepers = widget.viewModel.state.keepers.length;
        final totalCold = widget.viewModel.state.coldBuffer.length;
        final now = widget.viewModel.now;

        return DraggableScrollableSheet(
          expand: false,
          initialChildSize: 0.78,
          minChildSize: 0.5,
          maxChildSize: 0.94,
          builder: (context, scrollController) => Padding(
            padding: EdgeInsets.fromLTRB(
              18,
              14,
              18,
              MediaQuery.of(context).viewInsets.bottom + 18,
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                Center(
                  child: Container(
                    width: 38,
                    height: 4,
                    decoration: BoxDecoration(
                      color: palette.border,
                      borderRadius: BorderRadius.circular(999),
                    ),
                  ),
                ),
                const SizedBox(height: 14),
                Row(
                  children: [
                    Text(
                      'Search Keepers',
                      style: TextStyle(
                        fontSize: 18,
                        fontWeight: FontWeight.w700,
                        color: palette.textPrimary,
                      ),
                    ),
                    const Spacer(),
                    Text(
                      '$totalKeepers kept',
                      style: TextStyle(
                        fontSize: 12,
                        fontWeight: FontWeight.w600,
                        color: palette.keeperTint,
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                TextField(
                  key: const Key('search_keepers_input'),
                  controller: _queryController,
                  autofocus: true,
                  onChanged: (_) => setState(() {}),
                  decoration: InputDecoration(
                    hintText: 'Type keywords to search Keepers…',
                    prefixIcon: const Icon(Icons.search_rounded),
                    suffixIcon: query.isNotEmpty
                        ? IconButton(
                            icon: const Icon(Icons.close_rounded),
                            onPressed: () {
                              _queryController.clear();
                              setState(() {});
                            },
                          )
                        : null,
                  ),
                ),
                const SizedBox(height: 8),
                Wrap(
                  spacing: 8,
                  runSpacing: 4,
                  crossAxisAlignment: WrapCrossAlignment.center,
                  alignment: WrapAlignment.spaceBetween,
                  children: [
                    FilterChip(
                      key: const Key('toggle_cold_buffer_chip'),
                      selected: _includeColdBuffer,
                      onSelected: (v) => setState(() => _includeColdBuffer = v),
                      label: Text(
                        'Cold Buffer ($totalCold · Days 6–30)',
                        style: const TextStyle(fontSize: 12),
                      ),
                    ),
                    Text(
                      'Search-only · no walls',
                      style: TextStyle(
                        fontSize: 11.5,
                        color: palette.textSecondary,
                      ),
                    ),
                  ],
                ),
                const SizedBox(height: 10),
                Expanded(
                  child: _buildResults(
                    context,
                    scrollController,
                    query: query,
                    keepers: keepers,
                    coldMatches: coldMatches,
                    totalKeepers: totalKeepers,
                    now: now,
                  ),
                ),
              ],
            ),
          ),
        );
      },
    );
  }

  Widget _buildResults(
    BuildContext context,
    ScrollController scrollController, {
    required String query,
    required List<CaptureItem> keepers,
    required List<CaptureItem> coldMatches,
    required int totalKeepers,
    required DateTime now,
  }) {
    final palette = context.palette;

    if (query.trim().isEmpty && !_includeColdBuffer) {
      return Center(
        child: Padding(
          padding: const EdgeInsets.all(24),
          child: Text(
            totalKeepers == 0
                ? 'No Keepers yet.\nUse ! or keep: during capture, or tap Keep on any card.'
                : '$totalKeepers Keeper${totalKeepers == 1 ? '' : 's'} indexed.\nStart typing above to pull up what you need.',
            textAlign: TextAlign.center,
            style: TextStyle(
              fontSize: 14,
              height: 1.5,
              color: palette.textSecondary,
            ),
          ),
        ),
      );
    }

    if (keepers.isEmpty && coldMatches.isEmpty) {
      return Center(
        child: Text(
          'No matching notes found.',
          style: TextStyle(fontSize: 14, color: palette.textSecondary),
        ),
      );
    }

    return ListView(
      controller: scrollController,
      children: [
        for (final item in keepers) ...[
          _ArchiveResultCard(
            item: item,
            now: now,
            isCold: false,
            onCopy: () async {
              await Clipboard.setData(ClipboardData(text: item.text));
              widget.onShowToast('Copied to clipboard');
            },
            onDelete: () => widget.viewModel.deleteItemPermanently(item.id),
          ),
          const SizedBox(height: 8),
        ],
        if (_includeColdBuffer && coldMatches.isNotEmpty) ...[
          Padding(
            padding: const EdgeInsets.symmetric(vertical: 6),
            child: Text(
              'COLD BUFFER (RECOVERABLE BEFORE DAY 31)',
              style: TextStyle(
                fontSize: 11,
                fontWeight: FontWeight.w800,
                letterSpacing: 0.8,
                color: palette.textSecondary,
              ),
            ),
          ),
          for (final item in coldMatches) ...[
            _ArchiveResultCard(
              item: item,
              now: now,
              isCold: true,
              onRestore: () async {
                await widget.viewModel.restoreColdItem(item.id);
                widget.onShowToast('Restored to active RAM');
              },
              onKeep: () async {
                await widget.viewModel.keepItem(item.id);
                widget.onShowToast('Moved from Cold Buffer to Keepers');
              },
              onDelete: () => widget.viewModel.deleteItemPermanently(item.id),
            ),
            const SizedBox(height: 8),
          ],
        ],
      ],
    );
  }
}

class _ArchiveResultCard extends StatelessWidget {
  const _ArchiveResultCard({
    required this.item,
    required this.now,
    required this.isCold,
    required this.onDelete,
    this.onCopy,
    this.onRestore,
    this.onKeep,
  });

  final CaptureItem item;
  final DateTime now;
  final bool isCold;
  final VoidCallback onDelete;
  final VoidCallback? onCopy;
  final VoidCallback? onRestore;
  final VoidCallback? onKeep;

  @override
  Widget build(BuildContext context) {
    final palette = context.palette;
    return SurfaceCard(
      opacity: isCold ? 0.78 : 1.0,
      backgroundColor: palette.nowCard,
      padding: const EdgeInsets.symmetric(horizontal: 14, vertical: 12),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          if (item.title.isNotEmpty) ...[
            Text(
              item.title,
              style: TextStyle(
                fontSize: 13,
                fontWeight: FontWeight.w700,
                color: palette.textPrimary,
              ),
            ),
            const SizedBox(height: 3),
          ],
          Text(
            item.text,
            style: TextStyle(fontSize: 14, color: palette.textPrimary),
          ),
          const SizedBox(height: 8),
          Row(
            children: [
              Text(
                item.ageLabel(now),
                style: TextStyle(
                  fontSize: 11.5,
                  fontWeight: FontWeight.w600,
                  color: isCold ? palette.runwayAmber : palette.keeperTint,
                ),
              ),
              const Spacer(),
              if (onCopy != null)
                TextButton(
                  onPressed: onCopy,
                  style: TextButton.styleFrom(visualDensity: VisualDensity.compact),
                  child: const Text('Copy', style: TextStyle(fontSize: 12)),
                ),
              if (onRestore != null)
                TextButton(
                  key: Key('restore_${item.id}'),
                  onPressed: onRestore,
                  style: TextButton.styleFrom(visualDensity: VisualDensity.compact),
                  child: const Text('Restore', style: TextStyle(fontSize: 12)),
                ),
              if (onKeep != null)
                TextButton(
                  onPressed: onKeep,
                  style: TextButton.styleFrom(
                    visualDensity: VisualDensity.compact,
                    foregroundColor: palette.keeperTint,
                  ),
                  child: const Text('Keep', style: TextStyle(fontSize: 12)),
                ),
              IconButton(
                onPressed: onDelete,
                visualDensity: VisualDensity.compact,
                tooltip: 'Delete permanently',
                icon: Icon(
                  Icons.delete_outline_rounded,
                  size: 17,
                  color: palette.textSecondary,
                ),
              ),
            ],
          ),
        ],
      ),
    );
  }
}
