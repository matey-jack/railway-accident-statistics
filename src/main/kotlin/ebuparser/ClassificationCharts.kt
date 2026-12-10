package ebuparser

import java.io.File
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

const val CHARTS_HTML = "$CLASSIFICATION_DIR/charts.html"

typealias CsvRow = Map<String, String>

fun readCsvRows(text: String): List<CsvRow> {
    val rows = parseCsv(text).filter { row -> row.any { it.isNotBlank() } }
    val header = rows.first()
    return rows.drop(1).map { row -> header.zip(row).toMap() }
}

fun accidentYear(row: CsvRow): Int? =
    row["Datum"]
        ?.takeLast(4)
        ?.toIntOrNull()

// ---------- aggregations ----------

data class Stack(
    val label: String,
    val values: List<Int>,
)

// The small event types would each be a sliver, and some of them are just other names for a collision.
val mainEventTypes = listOf("Entgleisung", "Kollision", "Bahnübergangsunfall", "Fahrzeugbrand")
const val OTHER = "Sonstige"

fun reportsPerYearByEventType(reports: List<CsvRow>): Pair<List<String>, List<Stack>> {
    val series = mainEventTypes + OTHER
    val byYear = reports.groupBy { accidentYear(it) }.filterKeys { it != null }.mapKeys { it.key!! }
    // Every year in the range gets a column, so that gaps in the data show as gaps.
    val years = (byYear.keys.min()..byYear.keys.max()).toList()
    return series to
        years.map { year ->
            val ofYear = byYear[year].orEmpty()
            Stack(
                year.toString(),
                series.map { type ->
                    ofYear.count { report ->
                        val eventType = report["Ereignisart"].orEmpty()
                        if (type == OTHER) eventType !in mainEventTypes else eventType == type
                    }
                },
            )
        }
}

val causeGrades = listOf("ursächlich", "beitragend")

fun causeGradeCounts(reports: List<CsvRow>): List<Stack> =
    causeColumns.map { it.name }.map { column -> Stack(column, causeGrades.map { grade -> reports.count { it[column] == grade } }) }

data class Matrix(
    val rows: List<String>,
    val columns: List<String>,
    val counts: Map<Pair<String, String>, Int>,
)

fun actorByCategory(factors: List<CsvRow>): Matrix {
    fun byFrequency(column: String) =
        factors
            .groupingBy { it[column].orEmpty() }
            .eachCount()
            .entries
            .sortedByDescending { it.value }
            .map { it.key }
    return Matrix(
        byFrequency("Akteur"),
        byFrequency("Kategorie grob"),
        factors.groupingBy { it["Akteur"].orEmpty() to it["Kategorie grob"].orEmpty() }.eachCount(),
    )
}

data class Share(
    val label: String,
    val yes: Int,
    val known: Int,
)

val circumstanceColumns =
    listOf(
        "Kollision Schienenfahrzeuge",
        "Ersatzsignal oder Befehl",
        "Bauarbeiten",
        "Bahnübergang",
        "Störbetrieb",
        "Gefahrgut",
        "Brand",
    )

// Unknown (empty) is left out of the denominator, so the share is of the reports that say yes or no.
fun circumstanceShares(reports: List<CsvRow>): List<Share> =
    circumstanceColumns
        .map { column -> Share(column, reports.count { it[column] == "1" }, reports.count { it[column] == "1" || it[column] == "0" }) }
        .sortedByDescending { it.yes.toDouble() / it.known.coerceAtLeast(1) }

data class Casualties(
    val report: String,
    val place: String,
    val date: String,
    val time: Double,
    val deaths: Int?,
    val injured: Int,
)

fun casualties(reports: List<CsvRow>): List<Casualties> =
    reports.mapNotNull { row ->
        val injured = row["Verletzte"]?.toIntOrNull() ?: return@mapNotNull null
        val year = accidentYear(row) ?: return@mapNotNull null
        val dayOfYear = row["Datum"].orEmpty().split('.').let { (it[1].toIntOrNull() ?: 1) - 1 + ((it[0].toIntOrNull() ?: 1) - 1) / 31.0 }
        Casualties(
            row["Bericht"].orEmpty(),
            row["Ort"].orEmpty(),
            row["Datum"].orEmpty(),
            year + dayOfYear / 12,
            row["Tote"]?.toIntOrNull(),
            injured,
        )
    }

// ---------- SVG helpers ----------

private fun esc(text: String) =
    text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")

private fun f(value: Double) = String.format(Locale.ROOT, "%.1f", value)

private fun percent(value: Double) = String.format(Locale.GERMAN, "%.0f %%", value * 100)

// A tick step of 1, 2 or 5 times a power of ten, giving about five ticks.
fun niceStep(max: Double): Double {
    val raw = max / 5
    val magnitude = 10.0.pow(kotlin.math.floor(log10(raw.coerceAtLeast(1e-9))))
    return listOf(1.0, 2.0, 5.0, 10.0).map { it * magnitude }.first { it >= raw }
}

private fun niceMax(max: Double): Double = niceStep(max).let { ceil(max / it) * it }

// The end away from the baseline is rounded, the baseline end is square.
private fun columnPath(
    x: Double,
    y: Double,
    w: Double,
    h: Double,
    round: Boolean,
): String {
    val r = if (round) minOf(4.0, h, w / 2) else 0.0
    return "M${f(
        x,
    )},${f(y + h)}V${f(y + r)}Q${f(x)},${f(y)} ${f(x + r)},${f(y)}H${f(x + w - r)}Q${f(x + w)},${f(y)} ${f(x + w)},${f(y + r)}V${f(
        y + h,
    )}Z"
}

private fun barPath(
    x: Double,
    y: Double,
    w: Double,
    h: Double,
    round: Boolean,
): String {
    val r = if (round) minOf(4.0, w, h / 2) else 0.0
    return "M${f(x)},${f(y)}H${f(x + w - r)}Q${f(x + w)},${f(y)} ${f(x + w)},${f(y + r)}V${f(y + h - r)}Q${f(x + w)},${f(y + h)} ${f(
        x + w - r,
    )},${f(y + h)}H${f(x)}Z"
}

private fun tip(text: String) = """ data-tip="${esc(text)}" tabindex="0""""

private fun legend(series: List<String>) =
    series.withIndex().joinToString("", "<div class=\"legend\">", "</div>") { (i, name) ->
        """<span><i style="background:var(--series-${i + 1})"></i>${esc(name)}</span>"""
    }

private fun table(
    header: List<String>,
    rows: List<List<String>>,
) = buildString {
    append("<details><summary>Tabelle</summary><table><thead><tr>")
    header.forEach { append("<th>${esc(it)}</th>") }
    append("</tr></thead><tbody>")
    rows.forEach { row ->
        append("<tr>")
        row.forEach { append("<td>${esc(it)}</td>") }
        append("</tr>")
    }
    append("</tbody></table></details>")
}

private fun figure(
    title: String,
    subtitle: String,
    body: String,
    note: String,
) = """<section><h2>${esc(title)}</h2><p class="sub">${esc(subtitle)}</p>$body<p class="note">${esc(note)}</p></section>"""

// ---------- charts ----------

fun stackedColumns(
    series: List<String>,
    stacks: List<Stack>,
): String {
    val width = 760.0
    val height = 300.0
    val left = 36.0
    val bottom = 24.0
    val top = 8.0
    val plotH = height - top - bottom
    val band = (width - left) / stacks.size
    val barW = minOf(24.0, band - 4)
    val max = niceMax(stacks.maxOf { it.values.sum() }.toDouble())
    val step = niceStep(max)
    val scale = plotH / max
    val svg = StringBuilder("""<svg viewBox="0 0 $width $height" role="img">""")
    var tick = 0.0
    while (tick <= max) {
        val y = top + plotH - tick * scale
        svg.append("""<line class="grid" x1="$left" x2="$width" y1="${f(y)}" y2="${f(y)}"/>""")
        svg.append("""<text class="tick" x="${left - 6}" y="${f(y + 4)}" text-anchor="end">${tick.toInt()}</text>""")
        tick += step
    }
    stacks.forEachIndexed { i, stack ->
        val x = left + i * band + (band - barW) / 2
        var base = top + plotH
        val lastNonZero = stack.values.indexOfLast { it > 0 }
        stack.values.forEachIndexed { s, value ->
            if (value == 0) return@forEachIndexed
            val h = value * scale
            // The 2px gap in the surface colour separates the segments.
            val drawn = if (s == lastNonZero) h else (h - 2).coerceAtLeast(1.0)
            svg.append(
                """<path fill="var(--series-${s + 1})" d="${columnPath(x, base - h, barW, drawn, s == lastNonZero)}"${tip(
                    "${stack.label} · ${series[s]}: $value",
                )}/>""",
            )
            base -= h
        }
        if (i % 2 == 0 || stacks.size <= 12) {
            svg.append("""<text class="tick" x="${f(x + barW / 2)}" y="${height - 6}" text-anchor="middle">${esc(stack.label)}</text>""")
        }
    }
    svg.append("""<line class="axis" x1="$left" x2="$width" y1="${top + plotH}" y2="${top + plotH}"/></svg>""")
    return legend(series) + svg +
        table(
            listOf("Jahr") + series + "gesamt",
            stacks.map { listOf(it.label) + it.values.map(Int::toString) + it.values.sum().toString() },
        )
}

fun stackedBars(
    series: List<String>,
    stacks: List<Stack>,
    total: Int,
): String {
    val width = 760.0
    val labelW = 210.0
    val row = 30.0
    val barH = 20.0
    val endLabelW = 40.0
    val height = stacks.size * row + 24
    val max = niceMax(stacks.maxOf { it.values.sum() }.toDouble())
    val scale = (width - labelW - endLabelW) / max
    val svg = StringBuilder("""<svg viewBox="0 0 $width $height" role="img">""")
    var tick = 0.0
    while (tick <= max) {
        val x = labelW + tick * scale
        svg.append("""<line class="grid" x1="${f(x)}" x2="${f(x)}" y1="0" y2="${height - 20}"/>""")
        svg.append("""<text class="tick" x="${f(x)}" y="${height - 6}" text-anchor="middle">${tick.toInt()}</text>""")
        tick += niceStep(max)
    }
    stacks.forEachIndexed { i, stack ->
        val y = i * row + (row - barH) / 2
        svg.append("""<text class="label" x="${labelW - 8}" y="${f(y + barH / 2 + 4)}" text-anchor="end">${esc(stack.label)}</text>""")
        var x = labelW
        val lastNonZero = stack.values.indexOfLast { it > 0 }
        stack.values.forEachIndexed { s, value ->
            if (value == 0) return@forEachIndexed
            val w = value * scale
            val drawn = if (s == lastNonZero) w else (w - 2).coerceAtLeast(1.0)
            svg.append(
                """<path fill="var(--series-${s + 1})" d="${barPath(x, y, drawn, barH, s == lastNonZero)}"${tip(
                    "${stack.label} · ${series[s]}: $value von $total Berichten",
                )}/>""",
            )
            x += w
        }
        svg.append("""<text class="value" x="${f(x + 6)}" y="${f(y + barH / 2 + 4)}">${stack.values.sum()}</text>""")
    }
    svg.append("""<line class="axis" x1="$labelW" x2="$labelW" y1="0" y2="${height - 20}"/></svg>""")
    return legend(series) + svg +
        table(
            listOf("Spalte") + series + "zusammen",
            stacks.map {
                listOf(it.label) + it.values.map(Int::toString) +
                    it.values.sum().toString()
            },
        )
}

// Steps of the blue ramp, light to dark; the darker half takes white text.
private val blueRamp = listOf("#cce3fd", "#9dc8f7", "#6aabf1", "#338ced", "#2370cd", "#1757ac", "#0e3d7e")

fun heatmap(matrix: Matrix): String {
    val labelW = 230.0
    val cellW = 84.0
    val cellH = 26.0
    val headerH = 24.0
    val width = labelW + matrix.columns.size * cellW
    val height = headerH + matrix.rows.size * cellH
    val max = matrix.counts.values.max()
    val svg = StringBuilder("""<svg viewBox="0 0 $width $height" role="img" style="max-width:${width.toInt()}px">""")
    matrix.columns.forEachIndexed { c, column ->
        svg.append("""<text class="tick" x="${f(labelW + c * cellW + cellW / 2)}" y="16" text-anchor="middle">${esc(column)}</text>""")
    }
    matrix.rows.forEachIndexed { r, rowName ->
        val y = headerH + r * cellH
        svg.append("""<text class="label" x="${labelW - 8}" y="${f(y + cellH / 2 + 4)}" text-anchor="end">${esc(rowName)}</text>""")
        matrix.columns.forEachIndexed { c, column ->
            val count = matrix.counts[rowName to column] ?: 0
            val x = labelW + c * cellW
            if (count == 0) {
                svg.append("""<rect class="empty" x="${f(x)}" y="${f(y)}" width="${cellW - 2}" height="${cellH - 2}" rx="3"/>""")
            } else {
                // Square-root steps, so that the few large cells don't wash out the many small ones.
                val step = ((sqrt(count.toDouble()) / sqrt(max.toDouble())) * (blueRamp.size - 1)).toInt()
                val ink = if (step >= 3) "#ffffff" else "#0b0b0b"
                svg.append(
                    """<rect fill="${blueRamp[step]}" x="${f(x)}" y="${f(y)}" width="${cellW - 2}" height="${cellH - 2}" rx="3"${tip(
                        "$rowName · $column: $count Faktoren",
                    )}/>""",
                )
                svg.append(
                    """<text x="${f(
                        x + cellW / 2 - 1,
                    )}" y="${f(y + cellH / 2 + 3)}" text-anchor="middle" fill="$ink" class="cell">$count</text>""",
                )
            }
        }
    }
    svg.append("</svg>")
    return svg.toString() +
        table(
            listOf("Akteur") + matrix.columns,
            matrix.rows.map { r ->
                listOf(r) +
                    matrix.columns.map { c -> (matrix.counts[r to c] ?: 0).toString() }
            },
        )
}

fun shareBars(
    shares: List<Share>,
    total: Int,
): String {
    val width = 760.0
    val labelW = 210.0
    val row = 30.0
    val barH = 20.0
    val height = shares.size * row + 24
    val scale = (width - labelW - 50) / 1.0
    val svg = StringBuilder("""<svg viewBox="0 0 $width $height" role="img">""")
    listOf(0.0, 0.1, 0.2, 0.3, 0.4, 0.5).forEach { tick ->
        val x = labelW + tick * scale * 2
        svg.append("""<line class="grid" x1="${f(x)}" x2="${f(x)}" y1="0" y2="${height - 20}"/>""")
        svg.append("""<text class="tick" x="${f(x)}" y="${height - 6}" text-anchor="middle">${percent(tick)}</text>""")
    }
    shares.forEachIndexed { i, share ->
        val y = i * row + (row - barH) / 2
        val value = share.yes.toDouble() / share.known.coerceAtLeast(1)
        val w = value * scale * 2
        svg.append("""<text class="label" x="${labelW - 8}" y="${f(y + barH / 2 + 4)}" text-anchor="end">${esc(share.label)}</text>""")
        svg.append(
            """<path fill="var(--series-1)" d="${barPath(labelW, y, w, barH, true)}"${tip(
                "${share.label}: ${share.yes} von ${share.known} Berichten mit Angabe (${total - share.known} ohne)",
            )}/>""",
        )
        svg.append("""<text class="value" x="${f(labelW + w + 6)}" y="${f(y + barH / 2 + 4)}">${percent(value)}</text>""")
    }
    svg.append("""<line class="axis" x1="$labelW" x2="$labelW" y1="0" y2="${height - 20}"/></svg>""")
    return svg.toString() +
        table(
            listOf("Umstand", "ja", "mit Angabe", "Anteil"),
            shares.map {
                listOf(
                    it.label,
                    "${it.yes}",
                    "${it.known}",
                    percent(
                        it.yes.toDouble() / it.known,
                    ),
                )
            },
        )
}

fun casualtyScatter(points: List<Casualties>): String {
    val width = 760.0
    val height = 340.0
    val left = 40.0
    val top = 10.0
    val bottom = 24.0
    val right = 10.0
    val minYear = kotlin.math.floor(points.minOf { it.time })
    val maxYear = ceil(points.maxOf { it.time })
    val maxInjured = ceil(points.maxOf { it.injured } / 50.0) * 50
    val xOf = { t: Double -> left + (t - minYear) / (maxYear - minYear) * (width - left - right) }
    // Square-root scale: most accidents have a handful of injured, a few have more than a hundred.
    val yOf = { v: Int -> top + (height - top - bottom) * (1 - sqrt(v.toDouble()) / sqrt(maxInjured)) }
    val svg = StringBuilder("""<svg viewBox="0 0 $width $height" role="img">""")
    listOf(0, 5, 20, 50, 100, 150).filter { it <= maxInjured }.forEach { tick ->
        val y = yOf(tick)
        svg.append("""<line class="grid" x1="$left" x2="${width - right}" y1="${f(y)}" y2="${f(y)}"/>""")
        svg.append("""<text class="tick" x="${left - 6}" y="${f(y + 4)}" text-anchor="end">$tick</text>""")
    }
    var year = minYear.toInt()
    while (year <= maxYear) {
        if (year % 5 == 0) {
            svg.append("""<text class="tick" x="${f(xOf(year.toDouble()))}" y="${height - 6}" text-anchor="middle">$year</text>""")
        }
        year++
    }
    svg.append("""<line class="axis" x1="$left" x2="${width - right}" y1="${f(yOf(0))}" y2="${f(yOf(0))}"/>""")
    // Points with deaths come last, so they are drawn on top.
    points.sortedBy { (it.deaths ?: 0) > 0 }.forEach { p ->
        val series = if ((p.deaths ?: 0) > 0) 2 else 1
        val deaths = p.deaths?.toString() ?: "keine Angabe"
        svg.append(
            """<circle class="dot" cx="${f(xOf(p.time))}" cy="${f(yOf(p.injured))}" r="4.5" fill="var(--series-$series)"${tip(
                "${p.report} · ${p.place}, ${p.date}: ${p.injured} Verletzte, Tote: $deaths",
            )}/>""",
        )
    }
    // Only the few far-out points are named; the rest are in the tooltip and the table.
    points.filter { it.injured >= 40 || (it.deaths ?: 0) >= 5 }.forEach { p ->
        val x = xOf(p.time)
        val nearRightEdge = x > width - 160
        val name =
            p.place
                .removePrefix("Bf ")
                .substringBefore(" - ")
                .substringBefore(" – ")
        svg.append(
            """<text class="label" x="${f(if (nearRightEdge) x - 8 else x + 8)}" y="${f(yOf(p.injured) + 4)}" """ +
                """text-anchor="${if (nearRightEdge) "end" else "start"}">${esc(name)}</text>""",
        )
    }
    svg.append("</svg>")
    return legend(listOf("ohne genannte Tote", "mit Toten")) + svg +
        table(
            listOf("Bericht", "Ort", "Datum", "Verletzte", "Tote"),
            points.sortedByDescending { it.injured }.map {
                listOf(
                    it.report,
                    it.place,
                    it.date,
                    "${it.injured}",
                    it.deaths?.toString() ?: "",
                )
            },
        )
}

// ---------- page ----------

private val style =
    """
    :root { color-scheme: light; --surface:#ffffff; --page:#f9f9f9; --ink:#191919; --ink2:#666666; --grid:#e7e7e7; --axis:#c2c2c2;
      --series-1:#257de0; --series-2:#f47230; --series-3:#00b894; --series-4:#f2a600; --series-5:#ee7fac; --empty:#f3f3f3; }
    @media (prefers-color-scheme: dark) { :root { color-scheme: dark; --surface:#191919; --page:#0b0b0b; --ink:#efefef; --ink2:#9c9c9c;
      --grid:#303030; --axis:#474747; --series-1:#338ced; --series-2:#e76624; --series-3:#00a888; --series-4:#d28e05; --series-5:#e24d8b; --empty:#232323; } }
    body { margin:0; background:var(--page); color:var(--ink); font:14px/1.45 system-ui,-apple-system,"Segoe UI",sans-serif; }
    main { max-width:820px; margin:0 auto; padding:24px 16px 48px; }
    h1 { font-size:22px; margin:0 0 4px; } h2 { font-size:16px; margin:0 0 2px; }
    section { background:var(--surface); border-radius:8px; padding:20px; margin:20px 0; }
    .sub, .note, .intro { color:var(--ink2); margin:0 0 12px; } .note { font-size:12px; margin:8px 0 0; }
    svg { width:100%; height:auto; display:block; overflow:visible; }
    .grid { stroke:var(--grid); stroke-width:1; } .axis { stroke:var(--axis); stroke-width:1; }
    .tick { fill:var(--ink2); font-size:11px; font-variant-numeric:tabular-nums; }
    .label { fill:var(--ink); font-size:12px; } .value { fill:var(--ink2); font-size:12px; font-variant-numeric:tabular-nums; }
    .cell { font-size:11px; font-variant-numeric:tabular-nums; pointer-events:none; }
    .empty { fill:var(--empty); } .dot { stroke:var(--surface); stroke-width:2; }
    [data-tip] { cursor:default; outline:none; } [data-tip]:hover, [data-tip]:focus { opacity:.8; }
    .legend { display:flex; flex-wrap:wrap; gap:4px 16px; color:var(--ink2); font-size:12px; margin-bottom:8px; }
    .legend i { display:inline-block; width:10px; height:10px; border-radius:2px; margin-right:6px; vertical-align:-1px; }
    details { margin-top:8px; font-size:12px; } summary { color:var(--ink2); cursor:pointer; }
    table { border-collapse:collapse; margin-top:6px; font-variant-numeric:tabular-nums; }
    th, td { padding:2px 10px 2px 0; text-align:left; border-bottom:1px solid var(--grid); }
    #tip { position:fixed; pointer-events:none; background:var(--ink); color:var(--surface); font-size:12px; padding:4px 8px;
      border-radius:4px; display:none; max-width:320px; z-index:1; }
    """.trimIndent()

private val script =
    """
    const tip = document.getElementById('tip');
    function show(el, x, y) { tip.textContent = el.dataset.tip; tip.style.display = 'block';
      tip.style.left = Math.min(x + 12, innerWidth - tip.offsetWidth - 8) + 'px'; tip.style.top = (y + 12) + 'px'; }
    document.querySelectorAll('[data-tip]').forEach(el => {
      el.addEventListener('mousemove', e => show(el, e.clientX, e.clientY));
      el.addEventListener('mouseleave', () => tip.style.display = 'none');
      el.addEventListener('focus', () => { const r = el.getBoundingClientRect(); show(el, r.right, r.top); });
      el.addEventListener('blur', () => tip.style.display = 'none');
    });
    """.trimIndent()

fun chartsPage(
    reports: List<CsvRow>,
    factors: List<CsvRow>,
): String {
    val total = reports.size
    val (eventSeries, years) = reportsPerYearByEventType(reports)
    val points = casualties(reports)
    val sections =
        listOf(
            figure(
                "Untersuchte Unfälle je Unfalljahr, nach Ereignisart",
                "$total Untersuchungsberichte der BEU, nach dem Jahr des Unfalls",
                stackedColumns(eventSeries, years),
                "Die Zahl der Berichte hängt auch davon ab, wie viele Unfälle die Behörde untersucht hat; " +
                    "sie ist kein Maß für die Häufigkeit von Unfällen.",
            ),
            figure(
                "Berichte mit Faktoren je Ursachenkategorie",
                "Anzahl der $total Berichte, in denen die Kategorie ursächlich oder (nur) beitragend ist",
                stackedBars(causeGrades, causeGradeCounts(reports), total),
                "Ein Bericht kann in mehreren Zeilen zählen. Die drei Zeilen Fehlhandlung … sind Teil von Ursache Fehlhandlung, " +
                    "Ursache Bremse ist Teil von Ursache Fahrzeug. " +
                    "Beitragend schließt systemische Faktoren ein.",
            ),
            figure(
                "Unfallfaktoren nach Akteur und Kategorie",
                "Anzahl der ${factors.size} genannten Faktoren aus ${factors.map { it["Bericht"] }.distinct().size} Berichten, " +
                    "gleich ob ursächlich, beitragend oder systemisch",
                heatmap(actorByCategory(factors)),
                "Farbstufen nach der Quadratwurzel der Anzahl. " +
                    "EIU = Eisenbahninfrastrukturunternehmen, EVU = Eisenbahnverkehrsunternehmen, Ww = Weichenwärter.",
            ),
            figure(
                "Begleitumstände der Unfälle",
                "Anteil der Berichte mit dem Umstand, unter den Berichten mit einer Angabe dazu",
                shareBars(circumstanceShares(reports), total),
                "Berichte ohne Angabe sind nicht mitgezählt; die Anzahl steht im Tooltip und in der Tabelle.",
            ),
            figure(
                "Verletzte je Unfall im Zeitverlauf",
                "${points.size} Berichte, die eine Zahl der Verletzten nennen; senkrechte Achse in Wurzelskala",
                casualtyScatter(points),
                "Berichte ohne Zahl der Verletzten fehlen. Ein fehlender Punkt bedeutet also nicht, dass es keine Verletzten gab.",
            ),
        )
    return """<!DOCTYPE html>
<html lang="de"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Eisenbahnunfälle: Auswertung der Einordnungen</title><style>
$style
</style></head><body><main>
<h1>Eisenbahnunfälle: Auswertung der Einordnungen</h1>
<p class="intro">Alle Werte hat ein Sprachmodell aus den Zusammenfassungen der Untersuchungsberichte gelesen, nicht aus den Berichten selbst.</p>
${sections.joinToString("\n")}
</main><div id="tip"></div><script>
$script
</script></body></html>
"""
}

fun main() {
    val reports = readCsvRows(File(CLASSIFICATIONS_CSV).readText())
    val factors = readCsvRows(File("$CLASSIFICATION_DIR/factors.csv").readText())
    File(CHARTS_HTML).writeText(chartsPage(reports, factors))
    println("Wrote $CHARTS_HTML")
}
