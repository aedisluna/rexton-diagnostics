package dev.rexton.core
// Offline fixture. Excluded from the APK distributed to the vehicle owner.

data class LayoutFit(val sourceId:String,val minimumB0:Int,val minimumB1:Int,val fits:Boolean?)
data class EcuComparison(val b0Bytes:Int?,val b1Bytes:Int?,val layouts:List<LayoutFit>,val voltage18:Double?,val voltage19:Double?)
object EcuProfileComparison {
    // Minimum span from the source definitions under CtrlByte - 6, NOT hardware ECU identifiers.
    fun inspect(blocks:List<KwpBlock>):EcuComparison {
        fun data(command:LegacyKwpCommand)=blocks.lastOrNull{KwpResponses.baseCommand(it.reply.command)==command}
            ?.let{KwpResponses.parse(it.reply)}?.takeIf{it.status=="RAW_RECEIVED"}?.messages?.firstOrNull()?.payload?.drop(2)
        val b0=data(LegacyKwpCommand.BLOCK_B0);val b1=data(LegacyKwpCommand.BLOCK_B1)
        fun voltage(offset:Int)=b0?.takeIf{it.size==28}?.get(offset)?.takeIf{it!=255}?.div(10.0)
        return EcuComparison(b0?.size,b1?.size,listOf(Triple("900052",26,43),Triple("900053",38,88)).map{(id,a,b)->
            LayoutFit(id,a,b,if(b0==null || b1==null)null else b0.size>=a && b1.size>=b)
        },voltage(18),voltage(19))
    }
}
