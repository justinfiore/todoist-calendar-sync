package todoistcaldavsync.planner.messaging

import java.time.Instant

/** Candidate-to-candidate effects, never the calendar-baseline diff or scheduler predictions. */
final class ReviewComparison {
    static Map compare(Map previous, Map current) {
        if (!previous?.rangeStart || !previous.rangeEnd || !current?.rangeStart || !current.rangeEnd)
            return [available: false, entries: [], reason: 'Comparison unavailable: reviewed range or predecessor evidence is missing.']
        Instant start = [Instant.parse(previous.rangeStart), Instant.parse(current.rangeStart)].max()
        Instant end = [Instant.parse(previous.rangeEnd), Instant.parse(current.rangeEnd)].min()
        List<Map> entries = []
        Closure shared = { Map row -> row.start && row.end && start < end &&
            Instant.parse(row.start) >= start && Instant.parse(row.end) <= end }
        List<Map> before = (previous.agenda ?: []).findAll(shared).collect { new LinkedHashMap(it) }
        List<Map> after = (current.agenda ?: []).findAll(shared).collect { new LinkedHashMap(it) }
        int unchanged = 0
        before.removeAll { Map row ->
            int index = after.findIndexOf { it.taskId == row.taskId && it.start == row.start && it.end == row.end }
            if (index < 0) return false
            after.remove(index)
            unchanged++
            true
        }
        before.each { Map row ->
            int index = after.findIndexOf { it.taskId == row.taskId }
            Map next = index < 0 ? null : after.remove(index)
            entries << (new LinkedHashMap(next ?: row) + [effect: next ? 'Changed placement' : 'Removed placement',
                previousStart: row.start, previousEnd: row.end, start: next?.start, end: next?.end])
        }
        after.each { entries << (new LinkedHashMap(it) + [effect: 'Added placement']) }
        (previous.agenda ?: []).findAll { !shared(it) }.each {
            entries << (new LinkedHashMap(it) + [effect: 'Previous range only / outside shared scope'])
        }
        (current.agenda ?: []).findAll { !shared(it) }.each {
            entries << (new LinkedHashMap(it) + [effect: 'Current range only / outside shared scope'])
        }
        Set oldRisks = (previous.risks ?: [])*.taskId as Set
        Set newRisks = (current.risks ?: [])*.taskId as Set
        (current.risks ?: []).findAll { !oldRisks.contains(it.taskId) }.each {
            entries << (new LinkedHashMap(it) + [title: it.content, effect: 'New Deadline risk'])
        }
        (previous.risks ?: []).findAll { !newRisks.contains(it.taskId) }.each {
            entries << (new LinkedHashMap(it) + [title: it.content, effect: 'No longer in risk inventory'])
        }
        [available: true, entries: entries, unchanged: unchanged, remainingRisks: oldRisks.intersect(newRisks).size(),
         previousRiskCount: oldRisks.size(), riskCount: newRisks.size(),
         rangeChanged: previous.rangeStart != current.rangeStart || previous.rangeEnd != current.rangeEnd,
         previousRange: "${previous.rangeStart} to ${previous.rangeEnd}",
         currentRange: "${current.rangeStart} to ${current.rangeEnd}"]
    }
}
