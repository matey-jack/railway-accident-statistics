package ebuparser

import ebustats.aliases
import java.io.File
import kotlin.reflect.KClass
import kotlin.reflect.KProperty1
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.jvmErasure

const val CLASSIFICATIONS_CSV = "$CLASSIFICATION_DIR/classifications.csv"
const val COLUMNS_CSV = "$CLASSIFICATION_DIR/columns.csv"

// One row per list entry, so that a pivot table can group by vehicle, signal box or factor.
val listTables: Map<KProperty1<Classification, List<*>>, String> =
    mapOf(
        Classification::factors to "$CLASSIFICATION_DIR/factors.csv",
        Classification::signalBoxes to "$CLASSIFICATION_DIR/signal-boxes.csv",
        Classification::railVehicles to "$CLASSIFICATION_DIR/rail-vehicles.csv",
    )

private const val LIST_SEPARATOR = "; "
private const val ITEM_SEPARATOR = " / "
private val TITLE_DATE_REGEX = Regex("""\d\d\.\d\d\.\d\d\d\d""")

// The model doesn't always keep to the title format, so every part may be missing.
fun parseReportTitle(title: String): ReportTitle {
    val parts = title.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    val date = parts.lastOrNull()?.takeIf { TITLE_DATE_REGEX.matches(it) }
    val rest = if (date != null) parts.dropLast(1) else parts
    val eventType = rest.firstOrNull().orEmpty()
    return ReportTitle(
        eventType = aliases[eventType] ?: eventType,
        location = rest.drop(1).joinToString(", "),
        date = date ?: TITLE_DATE_REGEX.find(title)?.value.orEmpty(),
    )
}

// Everything the CSV files show about one report.
data class ClassifiedReport(
    val record: ClassificationRecord,
    val title: ReportTitle,
    val ebuEntry: EbuEntry?,
    val classification: Classification,
    val issues: List<String>,
)

fun classifyReport(
    record: ClassificationRecord,
    ebuEntries: List<EbuEntry>,
): ClassifiedReport {
    val title = parseReportTitle(record.title)
    val ebuMatch = findEbuEntry(ebuEntries, title)
    val parsed = parseClassification(record.response)
    return ClassifiedReport(record, title, ebuMatch.entry, parsed.classification, parsed.issues + listOfNotNull(ebuMatch.issue))
}

// 1 and 0, so that SUM and AVERAGE work directly; unknown stays empty, so that AVERAGE ignores it.
private fun renderValue(value: Any?): String =
    when (value) {
        null -> ""
        Tristate.YES -> "1"
        Tristate.NO -> "0"
        Tristate.UNKNOWN -> ""
        is Labeled -> value.label
        is Double -> if (value % 1.0 == 0.0) value.toLong().toString() else value.toString()
        else -> value.toString()
    }

private fun <T : Any> propertyValue(
    item: T,
    field: LlmFieldMeta,
): Any? =
    item::class
        .memberProperties
        .single { it.name == field.propertyName }
        .getter
        .call(item)

private fun renderListItem(item: Any): String =
    llmFields(item::class)
        .map { renderValue(propertyValue(item, it)) }
        .filter { it.isNotBlank() }
        .joinToString(ITEM_SEPARATOR)

// The cause columns summarise the factors, and factors.csv has them in full with their evidence.
private val summaryFields = llmFields(Classification::class).filter { it.propertyName != Classification::factors.name }

// One definition per column, so that the data and its description in COLUMNS_CSV can't diverge.
class CsvColumn(
    val name: String,
    val description: String,
    val values: String,
    val render: (ClassifiedReport) -> String,
)

private const val FROM_EBU_LIST = "aus der EBU-Liste, gefunden über das Datum"
private const val EMPTY_WHEN_UNKNOWN = "leer, wenn nicht genannt, also nicht unbedingt 0"

private fun labels(kClass: KClass<*>): String = labeledEntries(kClass).joinToString(", ") { it.label }

private fun fieldValues(field: LlmFieldMeta): String {
    val kClass = field.type.jvmErasure
    return when {
        kClass == Tristate::class -> "1 (ja), 0 (nein), leer (unbekannt)"
        isLabeledEnum(kClass) -> labels(kClass)
        kClass == Int::class || kClass == Double::class -> "Zahl; $EMPTY_WHEN_UNKNOWN"
        kClass == List::class -> {
            val itemFields =
                llmFields(
                    field.type.arguments
                        .single()
                        .type!!
                        .jvmErasure,
                )
            val parts =
                itemFields.joinToString(ITEM_SEPARATOR) { item ->
                    val itemClass = item.type.jvmErasure
                    if (isLabeledEnum(itemClass)) "${item.llmField.name} (${labels(itemClass)})" else item.llmField.name
                }
            "je Eintrag $parts; Einträge durch '${LIST_SEPARATOR.trim()}' getrennt, leere Teile fehlen"
        }
        else -> "Text"
    }
}

private fun fieldColumn(field: LlmFieldMeta) =
    CsvColumn(field.llmField.name, field.llmField.description, fieldValues(field)) { report ->
        when (val value = propertyValue(report.classification, field)) {
            is List<*> -> value.filterNotNull().joinToString(LIST_SEPARATOR, transform = ::renderListItem)
            else -> renderValue(value)
        }
    }

private val causeGradeValues =
    "${CauseGrade.CAUSAL.label}, wenn einer der Faktoren ursächlich ist; " +
        "${CauseGrade.CONTRIBUTING.label}, wenn sie nur beitragend oder systemisch sind; sonst ${CauseGrade.NO.label}; " +
        "leer, wenn die Antwort keine Unfallfaktoren enthält"

// The columns of all CSV files that identify the report.
private val reportColumns: List<CsvColumn> =
    listOf(
        CsvColumn("Bericht", "Nummer des Untersuchungsberichts.", "Text") { it.record.report },
        CsvColumn(
            "Ereignisart",
            "Art des Ereignisses, $FROM_EBU_LIST; ohne eindeutigen Eintrag aus dem Titel der Zusammenfassung.",
            "Text",
        ) {
            it.ebuEntry?.eventType ?: it.title.eventType
        },
        CsvColumn("Ort", "Ort des Unfalls, $FROM_EBU_LIST; ohne eindeutigen Eintrag aus dem Titel der Zusammenfassung.", "Text") {
            it.ebuEntry?.location ?: it.title.location
        },
        CsvColumn("Datum", "Datum des Unfalls aus dem Titel der Zusammenfassung.", "TT.MM.JJJJ") { it.title.date },
    )

val classificationColumns: List<CsvColumn> =
    reportColumns +
        listOf(
            CsvColumn("Streckennummer", "Nummer der Strecke, $FROM_EBU_LIST.", "Text; leer ohne eindeutigen Eintrag") {
                it.ebuEntry?.lineNumber.orEmpty()
            },
            CsvColumn("Streckenkilometer", "Kilometer der Unfallstelle, $FROM_EBU_LIST.", "Text; leer ohne eindeutigen Eintrag") {
                it.ebuEntry?.kilometre.orEmpty()
            },
        ) +
        summaryFields.map(::fieldColumn) +
        CsvColumn(
            "Sachschaden EUR",
            "Sachschaden Betrag in EUR; DM zum festen Kurs von $DM_PER_EUR DM je EUR umgerechnet, nicht inflationsbereinigt.",
            "Zahl; leer ohne Betrag",
        ) { renderValue(propertyDamageEur(it.classification)) } +
        causeColumns.map { column ->
            CsvColumn(column.name, column.description, causeGradeValues) { renderValue(causeGrade(it.classification.factors, column)) }
        } +
        listOf(
            CsvColumn("Begründung", "Kurze Begründung des Modells für die Einordnung.", "Text") {
                (it.record.response[REASONING_PROPERTY] as? String)?.trim().orEmpty()
            },
            CsvColumn(
                "Prüfhinweise",
                "Ungültige Antworten und Widersprüche; ein ungültiger Wert ist in seiner Spalte leer.",
                "Text; Hinweise durch '${LIST_SEPARATOR.trim()}' getrennt",
            ) { it.issues.joinToString(LIST_SEPARATOR) },
            CsvColumn("Modell", "Modell, das die Einordnung vorgenommen hat.", "Text") { it.record.model },
        )

fun classificationsCsv(reports: List<ClassifiedReport>): String =
    toCsv(listOf(classificationColumns.map { it.name }) + reports.map { report -> classificationColumns.map { it.render(report) } })

fun columnsCsv(): String =
    toCsv(listOf(listOf("Spalte", "Bedeutung", "Werte")) + classificationColumns.map { listOf(it.name, it.description, it.values) })

private fun isTwoLevel(field: LlmFieldMeta): Boolean =
    field.type.jvmErasure.java.enumConstants
        ?.firstOrNull() is TwoLevel

fun listTableCsv(
    reports: List<ClassifiedReport>,
    property: KProperty1<Classification, List<*>>,
): String {
    val itemClass =
        property.returnType.arguments
            .single()
            .type!!
            .jvmErasure
    val itemFields = llmFields(itemClass)
    val itemHeader =
        itemFields.flatMap { field ->
            val name = field.llmField.name
            if (isTwoLevel(field)) listOf("$name grob", name) else listOf(name)
        }
    val header = reportColumns.map { it.name } + listOf("Tote", "Verletzte", "Sachschaden EUR") + itemHeader

    val rows =
        reports.flatMap { report ->
            val classification = report.classification
            val reportPart =
                reportColumns.map { it.render(report) } +
                    listOf(
                        renderValue(classification.deaths),
                        renderValue(classification.injured),
                        renderValue(propertyDamageEur(classification)),
                    )
            property.get(classification).filterNotNull().map { item ->
                reportPart +
                    itemFields.flatMap { field ->
                        val value = propertyValue(item, field)
                        if (isTwoLevel(field)) {
                            listOf((value as TwoLevel?)?.coarse.orEmpty(), renderValue(value))
                        } else {
                            listOf(renderValue(value))
                        }
                    }
            }
        }
    return toCsv(listOf(header) + rows)
}

fun main() {
    // When a report was classified more than once, the latest answer counts.
    val records =
        readClassificationRecords(CLASSIFICATIONS_JSONL)
            .associateBy { it.report }
            .values
            .sortedBy { it.report }
    val ebuEntries = readEbuList()
    val reports = records.map { classifyReport(it, ebuEntries) }

    reports.filter { it.issues.isNotEmpty() }.forEach { report ->
        println("${report.record.report}:")
        report.issues.forEach { println("  $it") }
    }

    File(CLASSIFICATIONS_CSV).writeText(classificationsCsv(reports))
    println("Wrote ${reports.size} classifications to $CLASSIFICATIONS_CSV")
    File(COLUMNS_CSV).writeText(columnsCsv())
    println("Wrote $COLUMNS_CSV")
    listTables.forEach { (property, path) ->
        File(path).writeText(listTableCsv(reports, property))
        println("Wrote $path")
    }
}
