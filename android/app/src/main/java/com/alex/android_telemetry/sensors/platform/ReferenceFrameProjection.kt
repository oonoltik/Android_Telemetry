package com.alex.android_telemetry.sensors.platform

import kotlin.math.abs

/** Android rotation vectors must yield an orthonormal, right-handed matrix. */
internal object ReferenceFrameProjection {
    private const val G=9.80665
    data class Axes(val northG:Double,val eastG:Double,val upG:Double)

    fun valid(r:FloatArray):Boolean {
        if(r.size!=9 || r.any {!it.isFinite()}) return false
        fun dot(a:Int,b:Int)=(0..2).sumOf {r[a*3+it].toDouble()*r[b*3+it]}
        for(i in 0..2) if(abs(dot(i,i)-1)>0.05) return false
        for(i in 0..1) for(j in i+1..2) if(abs(dot(i,j))>0.05) return false
        val det=r[0].toDouble()*(r[4]*r[8]-r[5]*r[7])-
            r[1].toDouble()*(r[3]*r[8]-r[5]*r[6])+
            r[2].toDouble()*(r[3]*r[7]-r[4]*r[6])
        return det in .9..1.1
    }

    /** Rotation is validated at its update, not on every high-frequency frame. */
    fun project(r:FloatArray, values:FloatArray, includesGravity:Boolean):Axes? {
        if(r.size!=9 || values.size<3 || (0..2).any {!values[it].isFinite()}) return null
        fun row(i:Int)=(r[3*i].toDouble()*values[0]+r[3*i+1].toDouble()*values[1]+r[3*i+2].toDouble()*values[2])/G
        val east=row(0);val north=row(1);val up=row(2)-(if(includesGravity) 1.0 else 0.0)
        if(!east.isFinite() || !north.isFinite() || !up.isFinite()) return null
        return Axes(north,east,up)
    }
}
