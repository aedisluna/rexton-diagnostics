package dev.rexton.app

import dev.rexton.core.VehicleProfile
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.*
import java.nio.file.AtomicMoveNotSupportedException
import java.time.Instant
import org.json.JSONObject

object VehicleProfileJson {
    fun encode(p:VehicleProfile):JSONObject=JSONObject().put("schema_version",1)
        .put("engine_code",p.engineCode).put("engine_source",p.engineSource)
        .put("emissions_status","UNCONFIRMED").put("ecu_identification_status",p.ecuStatus)
        .put("ecu_variant_confirmed",false).put("ecu_model",p.ecuModel)
        .put("ecu_part_number",p.partNumber).put("ecu_hardware",p.hardware).put("ecu_software",p.software)
    fun decode(o:JSONObject):VehicleProfile {
        require(o.getInt("schema_version")==1){"Неизвестная версия профиля автомобиля"}
        require(o.getString("engine_code")=="D27DT"){"Профиль относится к другому двигателю"}
        fun field(key:String):String {
            val value=o.opt(key)
            if(value==null || value==JSONObject.NULL)return ""
            require(value is String){"Неверный тип поля $key"}
            return value
        }
        // Provenance is derived by the app, never trusted from a user-editable file.
        return VehicleProfile(field("ecu_model"),field("ecu_part_number"),field("ecu_hardware"),field("ecu_software")).normalized()
    }
    fun sessionEvent(base:JSONObject,p:VehicleProfile,observedStatus:String?=null):JSONObject=base
        .put("engine_code",p.engineCode).put("engine_source",p.engineSource)
        .put("ecu_identification_status",observedStatus ?: p.ecuStatus).put("ecu_variant_confirmed",false)
        .put("vehicle_profile",encode(p))
}

/** Same-directory atomic replacement. Read errors never overwrite the original file. */
class VehicleProfileStore(private val file:File) {
    @Volatile var current:VehicleProfile=VehicleProfile();private set
    @Volatile var error:String?=null;private set
    init {
        if(file.exists())try {
            require(file.length()<=16*1024){"Профиль слишком большой"}
            current=VehicleProfileJson.decode(JSONObject(file.readText(Charsets.UTF_8)))
        }catch(e:Exception){error="Профиль не прочитан; исходный файл сохранён: ${e.message}"}
    }
    @Synchronized fun save(profile:VehicleProfile) {
        val normalized=profile.normalized()
        val bytes=VehicleProfileJson.encode(normalized).put("saved_at",Instant.now()).toString().toByteArray(Charsets.UTF_8)
        require(bytes.size<=16*1024)
        file.parentFile?.mkdirs()
        val temp=File.createTempFile("vehicle-profile-",".tmp",file.absoluteFile.parentFile)
        try {
            FileOutputStream(temp).use{it.write(bytes);it.fd.sync()}
            check(VehicleProfileJson.decode(JSONObject(temp.readText(Charsets.UTF_8)))==normalized){"Проверка профиля перед сохранением не пройдена"}
            try {Files.move(temp.toPath(),file.toPath(),ATOMIC_MOVE,REPLACE_EXISTING)}
            catch(_:AtomicMoveNotSupportedException){Files.move(temp.toPath(),file.toPath(),REPLACE_EXISTING)}
            current=normalized;error=null
        }finally{temp.delete()}
    }
}
