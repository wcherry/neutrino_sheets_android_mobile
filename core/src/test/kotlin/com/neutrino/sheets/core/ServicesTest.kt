package com.neutrino.sheets.core

import com.neutrino.sheets.core.api.SheetsApi
import com.neutrino.sheets.core.editor.SheetEditor
import com.neutrino.sheets.core.editor.SheetPasteboard
import com.neutrino.sheets.core.model.SheetsSection
import com.neutrino.sheets.core.service.OfflineCopies
import com.neutrino.sheets.core.service.SheetContentService
import com.neutrino.sheets.core.service.SheetsDriveService
import com.neutrino.sheets.core.workbook.CellAddress
import com.neutrino.sheets.core.workbook.CellRange
import com.neutrino.sheets.core.workbook.CellStylePatch
import com.neutrino.sheets.core.workbook.SheetClipboard
import com.neutrino.sheets.core.workbook.SheetFile
import com.neutrino.sheets.core.workbook.SheetSelection
import com.neutrino.shared.core.FakeServer
import com.neutrino.shared.core.api.NeutrinoApps
import com.neutrino.shared.core.crypto.SecretStream
import com.neutrino.shared.core.crypto.FileCrypto
import com.neutrino.shared.core.keys.DeviceKeyCheck
import com.neutrino.shared.core.keys.InMemoryKeyringStore
import com.neutrino.shared.core.keys.KeyManager
import com.neutrino.shared.core.ooxml.XlsxCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MultipartReader
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executors

/** The services and the editor session against an in-memory server holding real ciphertext. */
class ServicesTest {
    private lateinit var fake: FakeServer
    private lateinit var tmp: File
    private lateinit var api: SheetsApi
    private lateinit var keys: InMemoryKeyringStore
    private lateinit var content: SheetContentService
    private lateinit var offline: OfflineCopies
    private lateinit var drive: SheetsDriveService
    /** The editor belongs to one thread, as it does in the app. */
    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + main)
    private val versions = HashMap<String, Long>()
    private var serverDown = false

    private val pasteboard = object : SheetPasteboard {
        var payload: SheetClipboard? = null
        var text: String? = null
        override fun write(clipboard: SheetClipboard?, text: String) { payload = clipboard; this.text = text }
        override fun readPayload() = payload
        override fun readText() = text
        override val hasContent get() = text != null
    }

    @Before
    fun setUp() = runBlocking(main) {
        fake = FakeServer()
        tmp = Files.createTempDirectory("sheets").toFile()
        fake.extraRoutes = { r, _ -> route(r) }
        api = fake.client(config = NeutrinoApps.sheets) { http, auth -> SheetsApi(http, auth) }
        api.retryPolicy = com.neutrino.shared.core.api.RetryPolicy.NONE
        api.auth.login(fake.email, fake.password)
        keys = InMemoryKeyringStore()
        val check = DeviceKeyCheck(api, keys)
        KeyManager(api, keys, check).provision()
        offline = OfflineCopies(File(tmp, "offline"))
        content = SheetContentService(api, { keys.load(fake.userId) }, check, offline)
        drive = SheetsDriveService(api, content, offline, scope) { !serverDown }
    }

    @After
    fun tearDown() {
        runCatching { fake.shutdown() }
        main.close()
        tmp.deleteRecursively()
    }

    private fun fileJson(id: String) = fake.files[id]!!.let {
        """{"id":"$id","name":"${it.name}","folderId":null,"sizeBytes":${it.blob.size},"mimeType":"${it.mimeType}","isStarred":false,"updatedAt":"2026-01-0${minOf(9, versions[id]?.toInt() ?: 1)}T00:00:00","contentVersion":${versions[id] ?: 1}}"""
    }

    private fun route(r: RecordedRequest): MockResponse? {
        val path = r.requestUrl!!.encodedPath
        Regex("/api/v1/drive/files/([^/]+)/info").matchEntire(path)?.let { m ->
            val id = m.groupValues[1]
            if (id !in fake.files) return fake.status(404)
            return fake.ok(fileJson(id).dropLast(1) + ""","yourRole":"owner"}""")
        }
        Regex("/api/v1/drive/files/([^/]+)/autosave").matchEntire(path)?.let { m ->
            val id = m.groupValues[1]
            val current = versions[id] ?: 1
            val expected = r.requestUrl!!.queryParameter("expectedContentVersion")?.toLong()
            if (expected != null && expected != current) return fake.status(409).setBody("""{"error":{"code":"CONTENT_VERSION_CONFLICT","message":"expected $expected, found $current"}}""")
            val boundary = r.getHeader("Content-Type")!!.substringAfter("boundary=")
            MultipartReader(r.body, boundary).use { reader -> fake.files[id] = fake.files[id]!!.copy(blob = reader.nextPart()!!.body.readByteArray()) }
            versions[id] = current + 1
            return fake.ok(fileJson(id))
        }
        return null
    }

    private fun editor(id: String) = SheetEditor(drive.item(id)!!, content, scope, pasteboard, autosaveDelayMs = 0)

    @Test
    fun aNewFilesKeyReachesEveryoneTheFolderNames() = runBlocking(main) {
        val agent = com.neutrino.shared.core.crypto.Sodium.boxKeyPair()
        fake.keyRecipients["reports"] = listOf(Triple("pat:t1", "agent", com.neutrino.shared.core.crypto.B64.encode(agent.publicKey)))
        val item = drive.createSpreadsheet("Plan", "reports")
        // The agent's copy opens the file itself.
        val copy = fake.keyRefs[item.id]!!["pat:t1"]!!
        val dek = FileCrypto.openSealedDek(copy.first, agent.secretKey)!!
        assertTrue(content.decrypt(fake.files[item.id]!!.blob, dek).isNotEmpty())
    }

    @Test
    fun aSpreadsheetIsCreatedAsARealEncryptedXlsxAndListed() = runBlocking(main) {
        val item = drive.createSpreadsheet("Budget", null)
        assertEquals("Budget.xlsx", item.name)
        assertEquals(XlsxCodec.MIME_TYPE, fake.files[item.id]!!.mimeType)
        assertFalse(XlsxCodec.isWorkbook(fake.files[item.id]!!.blob))
        drive.load(SheetsSection.HOME)
        assertEquals(listOf("Budget"), drive.items(SheetsSection.HOME).map { it.displayName })
        val loaded = content.load(item.id)
        assertEquals("Sheet1", loaded.file.sheets.single().name)
    }

    @Test
    fun editsSaveUnderTheGuardAndUndoRedo() = runBlocking(main) {
        val item = drive.createSpreadsheet("Budget", null)
        val ed = editor(item.id)
        ed.load()
        assertTrue(ed.isEditable)
        ed.commitEdit("Rent", CellAddress(1, 1))
        ed.commitEdit("1200", CellAddress(2, 1))
        ed.select(SheetSelection(CellAddress(1, 1), CellAddress(2, 1)))
        ed.applyStyle(CellStylePatch.bold(true), "Bold")
        ed.save()
        assertFalse(ed.hasUnsavedChanges.value)
        val stored = SheetFile.decode(FileCrypto.decryptFile(fake.files[item.id]!!.blob, content.load(item.id).dek))
        assertTrue("saves are NEB1 (#350)", SecretStream.hasNeb1Magic(fake.files[item.id]!!.blob))
        assertEquals("1200", stored.sheets[0].cells["B1"]!!.raw)
        assertEquals("bold", stored.sheets[0].cells["A1"]!!.cellStyle!!.fontWeight)

        ed.undo()
        assertNull(ed.activeSheet!!.cells["A1"]!!.cellStyle)
        ed.redo()
        assertEquals("bold", ed.activeSheet!!.cells["A1"]!!.cellStyle!!.fontWeight)

        // Somebody else saves meanwhile: the next save is refused, and keeping mine overwrites on purpose.
        versions[item.id] = 99
        ed.commitEdit("Mine", CellAddress(1, 2))
        ed.save()
        assertEquals(99L, ed.conflict.value!!.serverVersion)
        ed.keepLocalCopy()
        ed.save()
        assertNull(ed.conflict.value)
        assertFalse(ed.hasUnsavedChanges.value)
    }

    @Test
    fun copyPasteAndStructureThroughTheSession() = runBlocking(main) {
        val item = drive.createSpreadsheet("Grid", null)
        val ed = editor(item.id)
        ed.load()
        ed.commitEdit("1", CellAddress(1, 1))
        ed.commitEdit("=A1+1", CellAddress(1, 2))
        ed.select(SheetSelection(CellAddress(1, 1), CellAddress(1, 2)))
        ed.copySelection()
        ed.select(SheetSelection(CellAddress(3, 1)))
        ed.paste()
        assertEquals("=C1+1", ed.activeSheet!!.cells["C2"]!!.raw)
        ed.select(SheetSelection(CellAddress(1, 1)))
        ed.insertRows(before = true)
        assertEquals("1", ed.activeSheet!!.cells["A2"]!!.raw)
        ed.addSheet()
        assertEquals(listOf("Sheet1", "Sheet 2"), ed.sheetNames)
        ed.fill(CellRange(CellAddress(1, 1), CellAddress(1, 1)))
        ed.undo()
        assertEquals(1, ed.sheetNames.size)
    }

    @Test
    fun withTheServerUnreachableTheLastCopyOpensReadOnly() = runBlocking(main) {
        val item = drive.createSpreadsheet("Trip", null)
        val ed = editor(item.id)
        ed.load()
        ed.commitEdit("Tokyo", CellAddress(1, 1))
        ed.save()
        assertNotNull(offline.copy(item.id))
        assertFalse(String(offline.copy(item.id)!!.ciphertext, Charsets.ISO_8859_1).contains("Tokyo"))

        // Unreachable, as a phone with no signal finds it: nothing is listening.
        val offlineEditor = editor(item.id)
        serverDown = true
        fake.shutdown()
        offlineEditor.load()
        assertNotNull(offlineEditor.loadError.value, offlineEditor.offlineCopyAt.value)
        assertFalse(offlineEditor.isEditable)
        assertEquals("Tokyo", offlineEditor.activeSheet!!.cells["A1"]!!.raw)
    }

    @Test
    fun duplicateCarriesEverything() = runBlocking(main) {
        val item = drive.createSpreadsheet("Plan", null)
        val ed = editor(item.id)
        ed.load()
        ed.commitEdit("keep me", CellAddress(2, 2))
        ed.save()
        val copy = drive.duplicate(item.id)
        assertEquals("Plan copy.xlsx", copy.name)
        assertEquals("keep me", content.load(copy.id).file.sheets[0].cells["B2"]!!.raw)
    }

    // ── Formulas ────────────────────────────────────────────────────────────────────────────────

    private fun SheetEditor.value(id: String, tab: Int = 0) = file.value!!.sheets[tab].cells[id]?.value

    /** Waits for [condition], which a calculation in the background brings about. */
    private suspend fun eventually(what: String, condition: () -> Boolean) {
        repeat(500) { if (condition()) return; delay(10) }
        assertTrue(what, condition())
    }

    /** A1:A2 with their sum in B1, twice that in B2, and a second tab that reads the sum. */
    private suspend fun sums(): SheetEditor {
        val ed = editor(drive.createSpreadsheet("Sums", null).id)
        ed.load()
        ed.renameSheet(0, "Q3")
        ed.addSheet()
        ed.commitEdit("=Q3!B1+1", CellAddress(1, 1))
        ed.selectSheet(0)
        ed.commitEdit("2", CellAddress(1, 1))
        ed.commitEdit("3", CellAddress(1, 2))
        ed.commitEdit("=SUM(A1:A2)", CellAddress(2, 1))
        ed.commitEdit(" =B1*2", CellAddress(2, 2))
        eventually("the first results") { ed.value("B2") == "10" }
        return ed
    }

    @Test
    fun changingANumberRecalculatesWhatDependsOnItOnEveryTab() = runBlocking(main) {
        val ed = sums()
        assertEquals("=B1*2", ed.activeSheet!!.cells["B2"]!!.raw)
        ed.commitEdit("10", CellAddress(1, 1))
        eventually("the totals follow") { ed.value("B2") == "26" }
        assertEquals("14", ed.value("A1", tab = 1))
        ed.undo()
        eventually("and follow the undo") { ed.value("B2") == "10" }
        assertEquals("6", ed.value("A1", tab = 1))
        // The totals were no steps of their own: the one before this is the last formula typed.
        ed.undo()
        assertNull(ed.activeSheet!!.cells["B2"])
    }

    @Test
    fun quickEditsEndWithTheResultOfTheLast() = runBlocking(main) {
        val ed = sums()
        for (number in 1..20) ed.commitEdit(number.toString(), CellAddress(1, 1))
        ed.select(SheetSelection(CellAddress(1, 1)))
        ed.insertRows(before = true)
        ed.commitEdit("100", CellAddress(1, 2))
        eventually("the last number counts") { ed.value("B3") == "206" }
        assertEquals("104", ed.value("A1", tab = 1))
    }

    @Test
    fun aSaveHasTheResultsOfTheEditBeforeIt() = runBlocking(main) {
        val ed = sums()
        ed.commitEdit("10", CellAddress(1, 1))
        ed.save()
        assertFalse(ed.hasUnsavedChanges.value)
        val id = fake.files.keys.last()
        val stored = SheetFile.decode(FileCrypto.decryptFile(fake.files[id]!!.blob, content.load(id).dek))
        assertEquals("26", stored.sheets[0].cells["B2"]!!.value)
        assertEquals("14", stored.sheets[1].cells["A1"]!!.value)
    }

    @Test
    fun aFormulaTheEngineCannotWorkOutIsMarked() = runBlocking(main) {
        val ed = sums()
        ed.commitEdit("=2^A1", CellAddress(3, 1))
        ed.commitEdit("=C1+1", CellAddress(3, 2))
        eventually("they are marked") { ed.uncalculated.value.first() == setOf("C1", "C2") }
        ed.commitEdit("4", CellAddress(3, 1))
        eventually("the mark goes") { ed.uncalculated.value.first().isEmpty() && ed.value("C2") == "5" }
    }
}
