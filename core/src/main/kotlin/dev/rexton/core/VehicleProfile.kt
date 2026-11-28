package dev.rexton.core

/** Facts about the owner's car. These fields never select transport commands or numeric formulas. */
data class VehicleProfile(val ecuModel:String="",val partNumber:String="",val hardware:String="",val software:String="") {
    val engineCode:String get()="D27DT"
    val engineSource:String get()="OWNER_CONFIRMED"
    val hasEcuDetails:Boolean get()=listOf(ecuModel,partNumber,hardware,software).any{it.isNotBlank()}
    val ecuStatus:String get()=if(hasEcuDetails)"OWNER_ENTERED_UNVERIFIED"else"NOT_IDENTIFIED"
    init {
        require(listOf(ecuModel,partNumber,hardware,software).all{it.length<=120 && it.none(Char::isISOControl)}) {
            "В поле ECU допускается до 120 символов без переводов строк и управляющих знаков"
        }
    }
    fun normalized()=copy(ecuModel=ecuModel.trim(),partNumber=partNumber.trim(),hardware=hardware.trim(),software=software.trim())
    companion object {
        val manualVariants=setOf("UNKNOWN","D27DT_EU4")
        fun allowsManualVariant(id:String)=id in manualVariants
    }
}
