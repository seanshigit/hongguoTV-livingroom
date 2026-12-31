package com.hongguotv.core

import org.junit.Assert.*
import org.junit.Test
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class PhoneSearchServerTest {
    private fun formToken(page: String) = Regex("""name="form_token" value="([0-9a-f]{32})"""").find(page)?.groupValues?.get(1)
    private fun request(server: PhoneSearchServer,method: String="GET",path: String?=null,body: String="",headers: String="",host: String?=null): String {
        val uri=URI(server.url)
        return Socket("127.0.0.1",uri.port).use { socket ->
            socket.soTimeout=3000
            val bytes=body.toByteArray(Charsets.UTF_8)
            socket.getOutputStream().write(("$method ${path ?: uri.path} HTTP/1.1\r\nHost: ${host ?: uri.authority}\r\n"+headers+if(method=="POST") "Content-Type: application/x-www-form-urlencoded\r\nContent-Length: ${bytes.size}\r\n\r\n" else "\r\n").toByteArray()+bytes)
            socket.getInputStream().readBytes().toString(Charsets.UTF_8)
        }
    }
    @Test fun `phone form accepts one unicode search without reflecting it in HTML`() {
        val received=CountDownLatch(1); var query=""
        PhoneSearchServer("127.0.0.1",{ query=it;received.countDown() }).use { server ->
            val page=request(server)
            assertTrue(page.startsWith("HTTP/1.1 200")); assertTrue(page.contains("Cache-Control: no-store")); assertTrue(page.contains("form-action 'self'"))
            val value="测试 <script>alert(1)</script>"
            val reply=request(server,"POST",URI(server.url).path+"/submit","query="+URLEncoder.encode(value,"UTF-8")+"&form_token="+formToken(page))
            assertTrue(reply.startsWith("HTTP/1.1 200")); assertFalse(reply.contains(value))
            assertTrue(received.await(2,TimeUnit.SECONDS)); assertEquals(value,query)
            assertTrue(runCatching { request(server) }.isFailure)
        }
    }
    @Test fun `wrong token host and cross site posts cannot submit`() {
        var submitted=false
        PhoneSearchServer("127.0.0.1",{ submitted=true }).use { server ->
            assertTrue(request(server,path="/wrong").startsWith("HTTP/1.1 404"))
            assertTrue(request(server,host="evil.example").startsWith("HTTP/1.1 404"))
            assertTrue(request(server,"POST",URI(server.url).path+"/submit","query=test","Origin: http://evil.example\r\n").startsWith("HTTP/1.1 403"))
            assertFalse(submitted)
        }
    }
    @Test fun `wechat origin mismatch accepts only a form token obtained from the phone page`() {
        val received=CountDownLatch(1); var query=""
        PhoneSearchServer("127.0.0.1",{ query=it; received.countDown() }).use { server ->
            val page=request(server)
            val formToken=formToken(page)
            assertNotNull("The form needs its own unguessable submission token",formToken)
            val path=URI(server.url).path+"/submit"
            val origin="Origin: null\r\n"
            val bad=request(server,"POST",path,"query=test&form_token="+"0".repeat(32),origin)
            assertTrue(bad,bad.startsWith("HTTP/1.1 403"))
            val body="query="+URLEncoder.encode("聚宝仙盆第十五季","UTF-8")+"&form_token="+formToken
            val reply=request(server,"POST",path,body,origin)
            assertTrue(reply,reply.startsWith("HTTP/1.1 200"))
            assertTrue(received.await(2,TimeUnit.SECONDS)); assertEquals("聚宝仙盆第十五季",query)
        }
    }
    @Test fun `invalid and oversized input does not consume the session`() {
        PhoneSearchServer("127.0.0.1",{}).use { server ->
            val token=formToken(request(server))
            for(body in listOf("query=","query="+"x".repeat(81),"query=a&query=b","query=hello%0Aworld","query=%zz")) {
                val response=request(server,"POST",URI(server.url).path+"/submit",body+"&form_token="+token)
                assertTrue(response,response.startsWith("HTTP/1.1 400"))
            }
            assertTrue(request(server,"POST",URI(server.url).path+"/submit","query="+"x".repeat(4096)).startsWith("HTTP/1.1 413"))
            assertTrue(request(server).startsWith("HTTP/1.1 200"))
        }
    }
    @Test fun `closing or expiry makes a session unreachable`() {
        val closed=PhoneSearchServer("127.0.0.1",{}); closed.close()
        assertTrue(runCatching { request(closed) }.isFailure)
        val expired=CountDownLatch(1)
        PhoneSearchServer("127.0.0.1",{ fail("expired session submitted") },{ expired.countDown() },1).use { server ->
            assertTrue(expired.await(2,TimeUnit.SECONDS))
            assertTrue(runCatching { request(server) }.isFailure)
        }
    }

    @Test fun `close interrupts an active stalled client socket without firing callbacks`() {
        val callbacks=java.util.concurrent.atomic.AtomicInteger(0)
        val server=PhoneSearchServer("127.0.0.1",{ callbacks.incrementAndGet() },{ callbacks.incrementAndGet() })
        Socket("127.0.0.1",URI(server.url).port).use { socket ->
            socket.soTimeout=1500
            socket.getOutputStream().write("POST /".toByteArray())
            Thread.sleep(80)
            val t0=System.nanoTime()
            server.close()
            assertEquals(-1,runCatching { socket.getInputStream().read() }.getOrDefault(-1))
            val ms=(System.nanoTime()-t0)/1_000_000.0
            assertTrue("Active client socket must abort immediately on close(), took ${ms}ms",ms<1000.0)
        }
        Thread.sleep(60)
        assertEquals(0,callbacks.get())
    }
}
