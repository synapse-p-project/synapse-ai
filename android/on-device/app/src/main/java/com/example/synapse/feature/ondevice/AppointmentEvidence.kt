package com.example.synapse.feature.ondevice

import java.time.LocalDate
import java.time.LocalTime

/** Use the proposed event's anchors, plus adjacent replies about this same appointment. */
internal object AppointmentEvidence {
    private val dateWords = Regex("""(?<!\d)(?:\d{4}[-./]\d{1,2}[-./]\d{1,2}|(?:\d{4}년\s*)?(?:\d{1,2}월\s*)?\d{1,2}일|\d{1,2}[./]\d{1,2})(?!\d|간)|(?:(?:이번|다음)\s*주\s*)?[월화수목금토일]요일|오늘|내일|모레""")
    private val timeWords = Regex("""(?<!\d)(?:(?:오전|오후|아침|저녁|밤)\s*)?\d{1,2}\s*(?::\d{2}|시(?!간)(?:\s*(?:반|\d{1,2}\s*분))?)|정오|자정""")
    private val change = Regex("""변경|바꾸|바꿀|바꿔|늦춰|미루|미뤄|당겨|대신|수정""")
    private val yes = Regex("""좋아|좋습|좋네|그렇게|그래|알겠|오케이|오키|괜찮아|ㅇㅋ|확인했|동의|그때\s*보""")
    private val decline = Regex("""불참(?:할|하|이|합)|참석\s*(?:안\s*(?:할|해|하|합)|못\s*(?:할|해|하|합))|(?:나는|난|저는|저는요|전)\s*(?:안\s*(?:갈|가)|못\s*(?:갈|가)|빠질|빠질게)|두\s*분(?:이|만)?\s*(?:잘\s*)?만나""")

    fun context(all: List<PhoneMessage>, refs: List<PhoneMessage>, title: String, place: String): List<PhoneMessage> {
        val indices = all.indices.filter { all[it] in refs }
        val window = ArrayList<PhoneMessage>()
        val terms = title.split(' ').filter { it.length > 1 } + listOf(place).filter { it.length > 1 }
        val first = indices.first()
        // A change-only model citation may omit the immediately preceding original appointment.
        val original = (maxOf(0, first - 3) until first).lastOrNull { i ->
            terms.any { it in all[i].text } && timeWords.containsMatchIn(all[i].text)
        }
        if (original != null && (original+1 until first).all { yes.containsMatchIn(all[it].text) || change.containsMatchIn(all[it].text) }) {
            window += all.subList(original, first)
        }
        window += indices.map(all::get)
        for (i in (indices.last()+1)..minOf(all.lastIndex, indices.last()+3)) {
            val row = all[i]
            val shortReply = row.text.length <= 70 && (change.containsMatchIn(row.text) ||
                (row.isSelf && decline.containsMatchIn(row.text)) ||
                (yes.containsMatchIn(row.text) && !dateWords.containsMatchIn(row.text)))
            if (!shortReply) break
            window += row
        }
        return window
    }

    fun excludesReader(rows: List<PhoneMessage>): Boolean {
        val decision = rows.filter { it.isSelf }.lastOrNull {
            decline.containsMatchIn(it.text) || yes.containsMatchIn(it.text) || it.text.contains("참석할게")
        }
        if (decision != null) return decline.containsMatchIn(decision.text)
        val participants = rows.filterNot { it.isSelf }.map { it.sender }.distinct()
        if (participants.size < 2) return false
        // A named non-self invitee accepting an explicitly two-person plan rules out the reader.
        return rows.withIndex().any { (i, invitation) ->
            if (invitation.isSelf || !(invitation.text.contains("둘이") || invitation.text.contains("둘만"))) return@any false
            rows.drop(i + 1).any { reply ->
                !reply.isSelf && reply.sender != invitation.sender && reply.sender.isNotBlank() &&
                    reply.sender in invitation.text && yes.containsMatchIn(reply.text)
            }
        }
    }

    fun uniqueDate(rows: List<PhoneMessage>): LocalDate? {
        val mentions = rows.flatMap { row -> dateWords.findAll(row.text).map { EvidenceTime.date(it.value, row.sentDate) }.toList() }
        return mentions.distinct().singleOrNull()
    }

    fun agreedChange(rows: List<PhoneMessage>): Pair<Boolean, LocalTime?> {
        val revision = rows.indexOfLast { change.containsMatchIn(it.text) && timeWords.containsMatchIn(it.text) }
        if (revision <= 0 || rows.drop(revision + 1).none { it.sender != rows[revision].sender && yes.containsMatchIn(it.text) }) return false to null
        val replacement = timeWords.findAll(rows[revision].text).map { it.value }.singleOrNull() ?: return true to null
        EvidenceTime.time(replacement)?.let { return true to it }
        val explicit = rows.take(revision).flatMap { row -> timeWords.findAll(row.text).mapNotNull { EvidenceTime.time(it.value) }.toList() }
            .distinct().singleOrNull() ?: return true to null
        val adjusted = EvidenceTime.time((if (explicit.hour < 12) "오전 " else "오후 ") + replacement)
        // Only inherit AM/PM when the revision keeps the same hour. Other ambiguous proposals need review.
        return true to adjusted?.takeIf { it.hour == explicit.hour }
    }
}
