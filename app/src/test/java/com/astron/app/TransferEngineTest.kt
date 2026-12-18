package com.astron.app

import android.content.ContextWrapper
import com.astron.app.core.model.ItemStatus
import com.astron.app.core.model.PeerDevice
import com.astron.app.core.model.SessionState
import com.astron.app.core.model.TransferDirection
import com.astron.app.core.model.TransferItem
import com.astron.app.core.model.TransferManifest
import com.astron.app.core.model.TransferSession
import com.astron.app.core.model.TransportType
import com.astron.app.core.storage.StorageManager
import com.astron.app.data.HistoryRepository
import com.astron.app.data.PreferencesRepository
import com.astron.app.data.db.TransferDao
import com.astron.app.data.db.TransferFileEntity
import com.astron.app.data.db.TransferPersistenceManager
import com.astron.app.data.db.TransferSessionEntity
import com.astron.app.transfer.TransferEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class TransferEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var filesRoot: File
    private lateinit var dummyContext: ContextWrapper
    private lateinit var storageManager: StorageManager
    private lateinit var preferencesRepository: PreferencesRepository
    private lateinit var historyRepository: HistoryRepository
    private val createdEngines = mutableListOf<TransferEngine>()

    private fun createEngine(persistenceManager: TransferPersistenceManager? = null): TransferEngine =
        TransferEngine(
            context = dummyContext,
            storageManager = storageManager,
            preferencesRepository = preferencesRepository,
            historyRepository = historyRepository,
            persistenceManager = persistenceManager
        ).also { createdEngines.add(it) }

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        filesRoot = tempFolder.newFolder("engine_files")
        dummyContext = object : ContextWrapper(null) {
            override fun getSystemService(name: String): Any? = null
            override fun getApplicationContext(): android.content.Context = this
            override fun getPackageName(): String = "com.astron.app"
            override fun getFilesDir(): File = filesRoot
        }
        storageManager = StorageManager(dummyContext)
        preferencesRepository = PreferencesRepository(dummyContext)
        historyRepository = HistoryRepository(dummyContext)
    }

    @After
    fun tearDown() {
        createdEngines.forEach { runCatching { it.close() } }
        createdEngines.clear()
        Dispatchers.resetMain()
    }

    @Test
    fun testInitialPauseStateIsFalse() {
        val engine = createEngine()
        assertFalse(engine.isPaused.value)
    }

    @Test
    fun testTogglePauseTogglesStateFlow() {
        val engine = createEngine()
        assertFalse(engine.isPaused.value)

        engine.togglePause()
        assertTrue(engine.isPaused.value)

        engine.togglePause()
        assertFalse(engine.isPaused.value)
    }

    @Test
    fun testAwaitUnpauseBlocksAndResumes() = runBlocking {
        val engine = createEngine()
        engine.togglePause()
        assertTrue(engine.isPaused.value)

        val unpausedSignal = CompletableDeferred<Unit>()

        val waiterJob = async(Dispatchers.IO) {
            engine.awaitUnpause()
            unpausedSignal.complete(Unit)
        }

        delay(50)
        assertFalse("Should still be waiting while paused", unpausedSignal.isCompleted)

        // Now resume
        engine.togglePause()
        assertFalse(engine.isPaused.value)

        withTimeout(2000) {
            waiterJob.await()
            assertTrue(unpausedSignal.isCompleted)
        }
    }

    @Test
    fun testDismissSessionClearsActiveSession() {
        val engine = createEngine()
        assertNull(engine.currentSession.value)
        engine.dismissSession()
        assertNull(engine.currentSession.value)
    }

    @Test
    fun testCancelTransferPreservesCompletedAndFailedState() {
        val engine = createEngine()

        val field = TransferEngine::class.java.getDeclaredField("_currentSession")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val sessionFlow = field.get(engine) as kotlinx.coroutines.flow.MutableStateFlow<TransferSession?>

        // When COMPLETED, cancelTransfer should not overwrite with CANCELLED
        sessionFlow.value = TransferSession(
            sessionId = "s1",
            direction = TransferDirection.SEND,
            state = SessionState.COMPLETED
        )
        engine.cancelTransfer()
        assertEquals(SessionState.COMPLETED, engine.currentSession.value?.state)

        // When FAILED, cancelTransfer should not overwrite with CANCELLED
        sessionFlow.value = TransferSession(
            sessionId = "s2",
            direction = TransferDirection.SEND,
            state = SessionState.FAILED
        )
        engine.cancelTransfer()
        assertEquals(SessionState.FAILED, engine.currentSession.value?.state)

        // When TRANSFERRING, cancelTransfer should cancel
        sessionFlow.value = TransferSession(
            sessionId = "s3",
            direction = TransferDirection.SEND,
            state = SessionState.TRANSFERRING
        )
        engine.cancelTransfer()
        assertEquals(SessionState.CANCELLED, engine.currentSession.value?.state)
    }

    @Test
    fun testStopPeerDiscoveryCancelsTrackedWifiDirectAndAwareJobs() {
        val engine = createEngine()
        val p2pJob = Job()
        val awareJob = Job()

        val p2pField = TransferEngine::class.java.getDeclaredField("wifiDirectDiscoveryJob").apply { isAccessible = true }
        val awareField = TransferEngine::class.java.getDeclaredField("wifiAwareDiscoveryJob").apply { isAccessible = true }
        p2pField.set(engine, p2pJob)
        awareField.set(engine, awareJob)

        engine.stopPeerDiscovery()

        assertTrue("wifiDirectDiscoveryJob must be cancelled", p2pJob.isCancelled)
        assertTrue("wifiAwareDiscoveryJob must be cancelled", awareJob.isCancelled)
        assertNull(p2pField.get(engine))
        assertNull(awareField.get(engine))
    }

    @Test
    fun testInternetRelaySendWithoutPairingCodeFailsCleanly() = runBlocking {
        preferencesRepository.setRelayEndpoint("relay.example.com", 443, useTls = true)
        val engine = createEngine()
        val sample = tempFolder.newFile("relay_blank_code.txt").apply { writeText("abc") }
        val item = TransferItem(
            id = "r1",
            name = sample.name,
            size = sample.length(),
            mimeType = "text/plain",
            realFilePath = sample.absolutePath
        )
        val peerWithoutTokenOrCode = PeerDevice(
            id = "peer-relay-1",
            name = "RemotePeer",
            hostAddress = "",
            port = 443,
            transportType = TransportType.INTERNET_RELAY,
            pairingToken = null
        )

        engine.startSendTransfer(peerWithoutTokenOrCode, listOf(item))

        withTimeout(3_000) {
            while (engine.currentSession.value?.state != SessionState.FAILED) {
                delay(20)
            }
        }
        val err = engine.currentSession.value?.errorMessage ?: ""
        assertTrue("Must require real pairing code instead of astron fallback, got: $err", err.contains("pairing code", ignoreCase = true))
        engine.close()
    }

    @Test
    fun testResumeInterruptedSessionPreservesPersistedPeerPort() = runBlocking {
        val sample = tempFolder.newFile("resume_port.txt").apply { writeText("resume-content") }
        val entity = TransferSessionEntity(
            sessionId = "sess-port-61234",
            direction = TransferDirection.SEND,
            peerId = "peer-p",
            peerName = "CustomPortPeer",
            peerAddress = "127.0.0.1",
            peerPort = 61234,
            transportType = TransportType.OPTICAL_LIGHT, // Fails fast without attempting real socket
            totalBytes = sample.length(),
            transferredBytes = 0L,
            totalFiles = 1,
            verifiedFilesCount = 0,
            state = SessionState.PAUSED,
            startedAt = 100L,
            updatedAt = 200L,
            isInterrupted = true
        )
        val fileEntity = TransferFileEntity(
            fileId = "rf-1",
            sessionId = entity.sessionId,
            name = sample.name,
            size = sample.length(),
            mimeType = "text/plain",
            localUri = "file://${sample.absolutePath}",
            status = ItemStatus.PENDING
        )
        val fakeDao = object : TransferDao {
            override suspend fun insertSession(session: TransferSessionEntity) {}
            override suspend fun updateSession(session: TransferSessionEntity) {}
            override suspend fun insertFiles(files: List<TransferFileEntity>) {}
            override suspend fun updateFile(file: TransferFileEntity) {}
            override suspend fun getSessionById(sessionId: String): TransferSessionEntity? =
                if (sessionId == entity.sessionId) entity else null
            override suspend fun getFilesForSession(sessionId: String): List<TransferFileEntity> =
                if (sessionId == entity.sessionId) listOf(fileEntity) else emptyList()
            override suspend fun getInterruptedSessions(activeStates: List<SessionState>): List<TransferSessionEntity> = emptyList()
            override fun observeInterruptedSessions(activeStates: List<SessionState>): Flow<List<TransferSessionEntity>> = MutableStateFlow(emptyList())
            override suspend fun updateSessionProgress(sessionId: String, transferred: Long, now: Long) {}
            override suspend fun updateSessionState(sessionId: String, state: SessionState, isInterrupted: Boolean, now: Long) {}
            override suspend fun updateFileCheckpoint(fileId: String, transferred: Long, offset: Long, chunkIndex: Int, status: ItemStatus, now: Long) {}
            override suspend fun markFileStatus(fileId: String, finalBytes: Long, status: ItemStatus, now: Long) {}
            override suspend fun markActiveSessionsAsInterrupted(inProgressStates: List<SessionState>) {}
            override suspend fun deleteSession(sessionId: String) {}
            override suspend fun clearCompletedSessions() {}
        }

        val engine = createEngine(TransferPersistenceManager(fakeDao))

        val resumed = engine.resumeInterruptedSession(entity.sessionId)
        assertTrue(resumed)
        withTimeout(3_000) {
            while (engine.currentSession.value == null) {
                delay(10)
            }
        }
        assertEquals(61234, engine.currentSession.value?.peer?.port)
        withTimeout(3_000) {
            while (engine.currentSession.value?.state != SessionState.FAILED) {
                delay(10)
            }
        }
        engine.close()
    }
}
