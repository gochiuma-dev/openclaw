package ai.openclaw.app

import ai.openclaw.app.gateway.GatewayMethod
import ai.openclaw.app.gateway.GatewaySession
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class SessionRosterMessageBodiesTest {
  @Test
  fun backgroundWithholdsBodiesAndForegroundAsksForATranscriptReread() =
    runBlocking {
      var foreground = true
      var firstSocketIsCurrent = true
      var secondSocketIsCurrent = false
      val requests = mutableListOf<Pair<String, String?>>()

      fun lease(isCurrent: () -> Boolean) =
        GatewaySession.RequestLease(
          endpointStableId = "gateway",
          isCurrentImpl = isCurrent,
        ) { method, params, _, withEnqueue ->
          withEnqueue {}
          requests.add(method to params)
          ""
        }
      var activeLease: GatewaySession.RequestLease? = lease { firstSocketIsCurrent }
      val bodies = SessionRosterMessageBodies(wantBodies = { foreground }, captureLease = { activeLease })

      val results = mutableListOf<Boolean>()
      results += bodies.sync() // connect while visible
      results += bodies.sync() // unchanged
      foreground = false
      results += bodies.sync() // withhold
      results += bodies.sync() // unchanged
      foreground = true
      results += bodies.sync() // re-enable: transcript missed bodies
      foreground = false
      results += bodies.sync()
      // Reconnect while hidden: the new socket starts with bodies, so it must withhold again.
      firstSocketIsCurrent = false
      secondSocketIsCurrent = true
      activeLease = lease { secondSocketIsCurrent }
      results += bodies.sync()
      foreground = true
      results += bodies.sync()

      val subscribe = GatewayMethod.SessionsSubscribe.rawValue
      assertEquals(
        listOf(
          subscribe to """{"includeMessageBodies":true}""",
          subscribe to """{"includeMessageBodies":false}""",
          subscribe to """{"includeMessageBodies":true}""",
          subscribe to """{"includeMessageBodies":false}""",
          subscribe to """{"includeMessageBodies":false}""",
          subscribe to """{"includeMessageBodies":true}""",
        ),
        requests,
      )
      assertEquals(listOf(false, false, false, false, true, false, false, true), results)
    }

  @Test
  fun disconnectedSyncSendsNothing() =
    runBlocking {
      val bodies = SessionRosterMessageBodies(wantBodies = { false }, captureLease = { null })
      assertEquals(false, bodies.sync())
    }
}
