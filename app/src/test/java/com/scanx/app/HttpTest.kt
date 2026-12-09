package com.scanx.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class HttpTest {
    @Test
    fun readsRequestHeadAndCookies() {
        val req = Http.readRequest("POST /upload?x=1 HTTP/1.1\r\nHost: phone\r\nCookie: a=b; sx=tok\r\nContent-Length: 4\r\n\r\nbody".byteInputStream())!!
        assertEquals("POST", req.method)
        assertEquals("/upload", req.path)
        assertEquals("x=1", req.query)
        assertEquals("tok", req.cookie("sx"))
        assertEquals("4", req.header("Content-Length"))
    }

    @Test
    fun formsAndFileNames() {
        assertEquals(mapOf("pin" to "12 34"), Http.parseForm("pin=12%2034"))
        assertEquals("a b.pdf", Http.fileName("form-data; name=\"f\"; filename=\"C:\\\\docs\\\\a b.pdf\""))
        assertEquals("x.jpg", Http.fileName("form-data; name=\"f\"; filename=\"../../x.jpg\""))
        assertEquals("abc", Http.boundary("multipart/form-data; boundary=\"abc\""))
        assertNull(Http.boundary("text/plain"))
    }

    @Test
    fun multipartPartsSurviveLargeBinaryContent() {
        val r = java.util.Random(5)
        val b = "----Boundary7"
        for (size in listOf(0, 3, 100_000, 300_000)) {
            val one = ByteArray(size).also { r.nextBytes(it) }
            val two = "line\r\n--not-the-boundary\r\n".toByteArray()
            val body = ByteArrayOutputStream().apply {
                write("--$b\r\nContent-Disposition: form-data; name=\"files\"; filename=\"a.pdf\"\r\n\r\n".toByteArray())
                write(one)
                write("\r\n--$b\r\nContent-Disposition: form-data; name=\"files\"; filename=\"b.jpg\"\r\n\r\n".toByteArray())
                write(two)
                write("\r\n--$b--\r\n".toByteArray())
            }.toByteArray()
            val m = MultipartReader(LimitedInputStream(body.inputStream(), body.size.toLong()), b)
            val h1 = m.next()!!
            assertEquals("a.pdf", Http.fileName(h1["content-disposition"]))
            val o1 = ByteArrayOutputStream(); m.copyTo(o1, Long.MAX_VALUE)
            assertArrayEquals(one, o1.toByteArray())
            m.next()!!
            val o2 = ByteArrayOutputStream(); m.copyTo(o2, Long.MAX_VALUE)
            assertArrayEquals(two, o2.toByteArray())
            assertNull(m.next())
        }
    }
}
