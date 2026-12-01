// Copyright (c) 2026 IoTone, Inc.
// SPDX-License-Identifier: MIT
package io.iotone.switchback.xr

import androidx.xr.runtime.Session
import androidx.xr.runtime.math.BoundingBox
import androidx.xr.runtime.math.Vector3
import androidx.xr.runtime.math.Vector4
import androidx.xr.scenecore.AlphaMode
import androidx.xr.scenecore.CustomMesh
import androidx.xr.scenecore.KhronosUnlitMaterial
import androidx.xr.scenecore.MeshSubsetTopology
import androidx.xr.scenecore.VertexAttribute
import androidx.xr.scenecore.VertexAttributeType
import androidx.xr.scenecore.VertexLayout
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Line art as geometry. On additive glass a panel is a quad that writes
 * depth across its whole rectangle, lit or not, so a head-locked panel
 * hides whatever is behind it and fights anything at its own depth. Strokes
 * built as thin boxes have no backing at all. After MeshmoreXR's Prims.
 */
class Lines {
    private val pos = ArrayList<Float>()

    private fun quad(a: FloatArray, b: FloatArray, c: FloatArray, d: FloatArray) {
        for (p in arrayOf(a, b, c, a, c, d)) { pos.add(p[0]); pos.add(p[1]); pos.add(p[2]) }
    }

    /** A bar centred on (cx, cy) in the plane z = 0, [w] by [h], [d] deep; metres. */
    fun bar(cx: Float, cy: Float, w: Float, h: Float, d: Float = 0.002f): Lines {
        val x0 = cx - w / 2; val x1 = cx + w / 2; val y0 = cy - h / 2; val y1 = cy + h / 2; val z = d / 2
        fun v(x: Float, y: Float, zz: Float) = floatArrayOf(x, y, zz)
        quad(v(x0, y0, z), v(x1, y0, z), v(x1, y1, z), v(x0, y1, z))
        quad(v(x1, y0, -z), v(x0, y0, -z), v(x0, y1, -z), v(x1, y1, -z))
        quad(v(x1, y0, z), v(x1, y0, -z), v(x1, y1, -z), v(x1, y1, z))
        quad(v(x0, y0, -z), v(x0, y0, z), v(x0, y1, z), v(x0, y1, -z))
        quad(v(x0, y1, z), v(x1, y1, z), v(x1, y1, -z), v(x0, y1, -z))
        quad(v(x0, y0, -z), v(x1, y0, -z), v(x1, y0, z), v(x0, y0, z))
        return this
    }

    fun build(session: Session): CustomMesh {
        val n = pos.size / 3
        val vb = ByteBuffer.allocateDirect(n * 16).order(ByteOrder.nativeOrder())
        var lo = Vector3(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        var hi = Vector3(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (i in 0 until n) {
            val x = pos[i * 3]; val y = pos[i * 3 + 1]; val z = pos[i * 3 + 2]
            vb.putFloat(x); vb.putFloat(y); vb.putFloat(z)
            repeat(4) { vb.put(255.toByte()) }           // white: the material carries the colour
            lo = Vector3(minOf(lo.x, x), minOf(lo.y, y), minOf(lo.z, z))
            hi = Vector3(maxOf(hi.x, x), maxOf(hi.y, y), maxOf(hi.z, z))
        }
        vb.rewind()
        val ib = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
        for (i in 0 until n) ib.putInt(i)
        ib.rewind()
        return CustomMesh.BuilderFromMeshData(session, layout)
            .addVertexData(vb).setIndexData(ib)
            .addSubset(MeshSubsetTopology.TRIANGLES, 0, n)
            .setBounds(BoundingBox.fromMinMax(lo, hi))
            .build()
    }

    companion object {
        private val layout: VertexLayout by lazy {
            VertexLayout.Builder()
                .addAttribute(VertexAttribute.POSITION, VertexAttributeType.FLOAT3)
                .addAttribute(VertexAttribute.COLOR, VertexAttributeType.UBYTE4_NORM)
                .build()
        }

        fun rgb(c: Int) = Vector4(((c shr 16) and 0xFF) / 255f, ((c shr 8) and 0xFF) / 255f, (c and 0xFF) / 255f, 1f)

        /** One material per entity, always: sharing one aborts the renderer natively. */
        suspend fun material(session: Session, color: Int): KhronosUnlitMaterial =
            KhronosUnlitMaterial.create(session, AlphaMode.BLEND).apply { setBaseColorFactor(rgb(color)) }
    }
}
