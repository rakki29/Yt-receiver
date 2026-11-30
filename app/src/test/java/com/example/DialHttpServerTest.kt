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
}
