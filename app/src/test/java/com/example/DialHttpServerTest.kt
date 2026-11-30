package com.example

import com.linkradar.receiver.DialHttpServer
import com.linkradar.receiver.YouTubeDialLaunchRequest
import fi.iki.elonen.NanoHTTPD
import java.net.HttpURLConnection
import java.net.URL
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        onYouTubeCastRequest = {},
      )
    server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    try {
      val url = URL("http://127.0.0.1:${server.listeningPort}/ssdp/device-desc.xml")
      val connection = url.openConnection() as HttpURLConnection
      connection.requestMethod = "GET"
      assertEquals(200, connection.responseCode)
      assertTrue(connection.contentType.startsWith("application/xml"))
      val appUrl = connection.getHeaderField("Application-URL")
      assertEquals("http://127.0.0.1:${server.listeningPort}/apps/", appUrl)
      val body = connection.inputStream.bufferedReader().readText()
      assertTrue(body.contains("Linkradar Receiver"))
    } finally {
      server.stop()
    }
  }

  @Test
  fun `get apps YouTube returns valid DIAL XML`() {
    val server =
      DialHttpServer(
        port = 0,
        deviceUuid = "1234-5678",
        localIpProvider = { "127.0.0.1" },
        onYouTubeCastRequest = {},
      )
    server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    try {
      val url = URL("http://127.0.0.1:${server.listeningPort}/apps/YouTube")
      val connection = url.openConnection() as HttpURLConnection
      connection.requestMethod = "GET"
      assertEquals(200, connection.responseCode)
      val body = connection.inputStream.bufferedReader().readText()
      assertTrue(body.contains("<name>YouTube</name>"))
      assertTrue(body.contains("<state>stopped</state>"))
    } finally {
      server.stop()
    }
  }

  @Test
  fun `post apps YouTube parses video id and invokes launcher callback`() {
    var captured: YouTubeDialLaunchRequest? = null
    val server =
      DialHttpServer(
        port = 0,
        deviceUuid = "1234-5678",
        localIpProvider = { "127.0.0.1" },
        onYouTubeCastRequest = { captured = it },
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
      assertEquals("dQw4w9WgXcQ", captured?.videoId)
      assertEquals(42, captured?.startSeconds)
      val location = connection.getHeaderField("LOCATION")
      assertTrue(location.endsWith("/apps/YouTube/run"))
    } finally {
      server.stop()
    }
  }

  @Test
  fun `post apps YouTube accepts pairingCode with empty v parameter without 400`() {
    var captured: YouTubeDialLaunchRequest? = null
    val server =
      DialHttpServer(
        port = 0,
        deviceUuid = "1234-5678",
        localIpProvider = { "127.0.0.1" },
        onYouTubeCastRequest = { captured = it },
      )
    server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    try {
      val url = URL("http://127.0.0.1:${server.listeningPort}/apps/YouTube")
      val connection = url.openConnection() as HttpURLConnection
      connection.requestMethod = "POST"
      connection.doOutput = true
      connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
      connection.outputStream.use { it.write("v=&pairingCode=abc123-xyz".toByteArray()) }

      assertEquals(201, connection.responseCode)
      assertNull(captured?.videoId)
      assertEquals("abc123-xyz", captured?.pairingCode)
    } finally {
      server.stop()
    }
  }

  @Test
  fun `post apps YouTube extracts 11 char video id from raw text body`() {
    var captured: YouTubeDialLaunchRequest? = null
    val server =
      DialHttpServer(
        port = 0,
        deviceUuid = "1234-5678",
        localIpProvider = { "127.0.0.1" },
        onYouTubeCastRequest = { captured = it },
      )
    server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    try {
      val url = URL("http://127.0.0.1:${server.listeningPort}/apps/YouTube")
      val connection = url.openConnection() as HttpURLConnection
      connection.requestMethod = "POST"
      connection.doOutput = true
      connection.setRequestProperty("Content-Type", "text/plain")
      connection.outputStream.use { it.write("dQw4w9WgXcQ".toByteArray()) }

      assertEquals(201, connection.responseCode)
      assertEquals("dQw4w9WgXcQ", captured?.videoId)
    } finally {
      server.stop()
    }
  }

  @Test
  fun `post apps YouTube with empty payload still returns 201 and launches YouTube`() {
    var captured: YouTubeDialLaunchRequest? = null
    val server =
      DialHttpServer(
        port = 0,
        deviceUuid = "1234-5678",
        localIpProvider = { "127.0.0.1" },
        onYouTubeCastRequest = { captured = it },
      )
    server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    try {
      val url = URL("http://127.0.0.1:${server.listeningPort}/apps/YouTube")
      val connection = url.openConnection() as HttpURLConnection
      connection.requestMethod = "POST"
      connection.doOutput = true
      connection.outputStream.use { it.write(ByteArray(0)) }

      assertEquals(201, connection.responseCode)
      assertNotNull(captured)
      assertNull(captured?.videoId)
    } finally {
      server.stop()
    }
  }

  @Test
  fun `pause keeps DIAL session running and subsequent empty POST triggers RESUME_WAKE`() {
    val events = mutableListOf<YouTubeDialLaunchRequest>()
    val server =
      DialHttpServer(
        port = 0,
        deviceUuid = "1234-5678",
        localIpProvider = { "127.0.0.1" },
        onYouTubeCastRequest = { events.add(it) },
      )
    server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    try {
      // 1. Start cast session with a video
      val post1 = URL("http://127.0.0.1:${server.listeningPort}/apps/YouTube").openConnection() as HttpURLConnection
      post1.requestMethod = "POST"
      post1.doOutput = true
      post1.outputStream.use { it.write("v=dQw4w9WgXcQ".toByteArray()) }
      assertEquals(201, post1.responseCode)

      // 2. Pause while minimized in background
      val postPause = URL("http://127.0.0.1:${server.listeningPort}/apps/YouTube").openConnection() as HttpURLConnection
      postPause.requestMethod = "POST"
      postPause.doOutput = true
      postPause.outputStream.use { it.write("cmd=pause".toByteArray()) }
      assertEquals(201, postPause.responseCode)
      assertTrue(server.hasActiveSession())
      assertTrue(server.isPaused())

      // 3. Status endpoint still reports running so phone stays paired
      val statusConn = URL("http://127.0.0.1:${server.listeningPort}/apps/YouTube").openConnection() as HttpURLConnection
      assertEquals(200, statusConn.responseCode)
      val statusXml = statusConn.inputStream.bufferedReader().readText()
      assertTrue(statusXml.contains("<state>running</state>"))

      // 4. Resume/wake trigger
      val postResume = URL("http://127.0.0.1:${server.listeningPort}/apps/YouTube").openConnection() as HttpURLConnection
      postResume.requestMethod = "POST"
      postResume.doOutput = true
      postResume.outputStream.use { it.write("cmd=play".toByteArray()) }
      assertEquals(201, postResume.responseCode)
      assertEquals(com.linkradar.receiver.YouTubeDialAction.PAUSE, events[1].action)
      assertEquals(com.linkradar.receiver.YouTubeDialAction.RESUME_WAKE, events[2].action)

      // 5. Explicit DELETE stops the session
      val deleteConn = URL("http://127.0.0.1:${server.listeningPort}/apps/YouTube/run").openConnection() as HttpURLConnection
      deleteConn.requestMethod = "DELETE"
      assertEquals(200, deleteConn.responseCode)
      assertEquals(com.linkradar.receiver.YouTubeDialAction.STOP, events[3].action)
    } finally {
      server.stop()
    }
  }
}
