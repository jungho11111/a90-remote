package com.jjanggyu.a90remote

/**
 * 공기계(송출)와 보는 폰 사이의 바이너리 패킷 규칙.
 *
 *  0x01 설정  : [0x01][width u16 BE][height u16 BE][SPS/PPS ...]
 *  0x02 영상  : [0x02][H.264 NAL ...]
 *  0x03 썸네일: [0x03][JPEG ...]  (바둑판 보기용 저해상도 한 장)
 *
 * 텍스트 메시지는 그대로 JSON 제어(tap/swipe/touch_down/touch_move/touch_up/action/
 * quality/mode/snapshot/ping)로 주고받는다.
 */
object Protocol {

    const val TAG_CONFIG = 0x01
    const val TAG_VIDEO = 0x02
    const val TAG_THUMB = 0x03

    /** 설정 패킷: 디코더가 처음부터 바로 풀 수 있도록 SPS/PPS를 함께 보낸다. */
    fun config(width: Int, height: Int, csd: ByteArray): ByteArray {
        val out = ByteArray(5 + csd.size)
        out[0] = TAG_CONFIG.toByte()
        out[1] = ((width shr 8) and 0xFF).toByte()
        out[2] = (width and 0xFF).toByte()
        out[3] = ((height shr 8) and 0xFF).toByte()
        out[4] = (height and 0xFF).toByte()
        System.arraycopy(csd, 0, out, 5, csd.size)
        return out
    }

    /** 영상 패킷: 인코더가 준 access unit을 그대로 실어 보낸다. */
    fun video(data: ByteArray, offset: Int, length: Int): ByteArray {
        val out = ByteArray(1 + length)
        out[0] = TAG_VIDEO.toByte()
        System.arraycopy(data, offset, out, 1, length)
        return out
    }

    fun thumbnail(jpeg: ByteArray): ByteArray {
        val out = ByteArray(1 + jpeg.size)
        out[0] = TAG_THUMB.toByte()
        System.arraycopy(jpeg, 0, out, 1, jpeg.size)
        return out
    }
}
