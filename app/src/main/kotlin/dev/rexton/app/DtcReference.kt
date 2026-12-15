package dev.rexton.app

import dev.rexton.core.ManualDefinition
import org.json.JSONObject

internal val glowCodes = setOf("P0671","P0672","P0673","P0674","P0675")
internal const val XDI_MANUAL = "REXTON_XDI_2004"

internal fun readXdiIndex(rows: Sequence<String>): List<ManualDefinition> =
    rows.filter(String::isNotBlank).map { line ->
        val (code, page, title) = line.split('\t', limit = 3)
        require(page.toInt() in 384..535)
        ManualDefinition(code, title, "Rexton 2.7 XDi · DI10", "2004.4", page, XDI_MANUAL,
            "https://www.manualslib.com/manual/1101884/Ssangyong-2004-Rexton-2-7xdi.html?page=$page")
    }.toList()

internal fun references(catalog: List<ManualDefinition>, code: String, variant: String) =
    catalog.filter { it.code == code }.sortedBy {
        when {
            variant == "D27DT_EU4" && variant in it.ecuProfile.split('|') -> 0
            it.ecuProfile == XDI_MANUAL -> 1
            "D27DT_EU4" in it.ecuProfile.split('|') -> 2
            else -> 3
        }
    }

/** Only the validated KWP engine address is automatic. Standard OBD needs a selection. */
internal fun engineReference(
    catalog: List<ManualDefinition>, code: String, ecu: String?, kwp: Boolean, selectedEcu: String?,
    variant: String = "UNKNOWN"
): ManualDefinition? {
    if (ecu == null || ecu != (if (kwp) "10" else selectedEcu)) return null
    return references(catalog, code, variant).firstOrNull()
}

internal fun ManualDefinition.scopeLabel(variant: String): String = when {
    ecuProfile == XDI_MANUAL -> "Справочно · Rexton 2.7 XDi, 2004"
    "D27DT_EU4" !in ecuProfile.split('|') -> "Для другого двигателя · D27DTP Euro 4. Применимость к D27DT не подтверждена."
    variant == "D27DT_EU4" -> "D27DT Euro 4 · выбранный справочник"
    else -> "Справочно · D27DT Euro 4. Версия ЭБУ не подтверждена."
}

internal fun JSONObject.withReference(definition: ManualDefinition?, variant: String) = this
    .put("description", definition?.description ?: JSONObject.NULL)
    .put("description_scope", definition?.scopeLabel(variant) ?: JSONObject.NULL)
    .put("manual_profile", definition?.ecuProfile ?: JSONObject.NULL)
    .put("manual", definition?.manual ?: JSONObject.NULL)
    .put("manual_edition", definition?.edition ?: JSONObject.NULL)
    .put("manual_page", definition?.page ?: JSONObject.NULL)
    .put("source_url", definition?.sourceUrl ?: JSONObject.NULL)
