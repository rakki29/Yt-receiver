package com.example

import com.linkradar.receiver.DialHttpServer
import fi.iki.elonen.NanoHTTPD
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DialHttpServerTest {

  @Test
  fun `device description returns Application-URL header`() {
    val server =
      DialHttpServer(
        port = 0,
        deviceUuid = "1234-5678",
        localIpProvider = { "127.0.0.1" },
        onYouTubeCastRequest = { _, _ -> },
      )
    server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    try {
      val url = URL("http://127.0.0.1:${server.listeningPort}/ssdp/device-desc.xml")
      val connection = url.openConnection() as HttpURLConnection
      connection.requestMethod = "GET"
      assertEquals(200, connection.responseCode)
      val appUrl = connection.getHeaderField("Application-URL")
      assertEquals("http://127.0.0.1:${server.listeningPort}/apps/", appUrl)
      val body = connection.inputStream.bufferedReader().readText()
      assertTrue(body.contains("Linkradar Receiver"))
    } finally {
      server.stop()
    }
  }

  @Test
  fun `post apps YouTube parses video id and invokes launcher callback`() {
    var capturedVideoId: String? = null
    var capturedStartSeconds = -1
    val server =
      DialHttpServer(
        port = 0,
        deviceUuid = "1234-5678",
        localIpProvider = { "127.0.0.1" },
        onYouTubeCastRequest = { videoId, start ->
          capturedVideoId = videoId
          capturedStartSeconds = start
        },
      )
    server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    try {
      val url = URL("http://127.0.0.1:${server.listeningPort}/apps/YouTube")
      val connection = url.openConnection() as HttpURLConnection
      connection.requestMethod = "POST"
      connection.doOutput = true
      connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
      connection.outputStream.use { it.write("v=dQw4w9WgXcQ&t=42s".toByteArray()) }

      assertEquals(201, connection.responseCode)
      assertEquals("dQw4w9WgXcQ", capturedVideoId)
      assertEquals(42, capturedStartSeconds)
      val location = connection.getHeaderField("LOCATION")
      assertTrue(location.endsWith("/apps/YouTube/run"))
    } finally {
      server.stop()
    }
  }
}
