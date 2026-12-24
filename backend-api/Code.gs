/**
 * Anudip Student Care - Google Apps Script Web App Webhook
 *
 * Connects both existing spreadsheets to server.ts (GOOGLE_SHEETS_WEBHOOK):
 *   1. Responce Table              -> 1eqcD5GyRFexRTgMTFkrBV-CcWpsmEnC2wjLlD_-4X5k
 *   2. Responce_table_For_new_User -> 1ssdr88b1SMyv-qZxQVxceZnfXEvlda8Wd3ol-YCNWkI
 *
 * Guarantees:
 * - Preserves all existing sheet data and Row 1 column headers.
 * - Never overwrites or modifies existing student rows on duplicate logins/submissions.
 * - Uses LockService to prevent concurrent duplicate inserts.
 * - Supports optional WEBHOOK_SECRET via Script Properties.
 */

var CONFIG = {
  EXISTING_STUDENT_SPREADSHEET_ID: '1eqcD5GyRFexRTgMTFkrBV-CcWpsmEnC2wjLlD_-4X5k', // Responce Table
  NEW_STUDENT_SPREADSHEET_ID: '1ssdr88b1SMyv-qZxQVxceZnfXEvlda8Wd3ol-YCNWkI',      // Responce_table_For_new_User
  CMIS_ID_SPREADSHEET_ID: '19Yfv_onEZ53GkXlCugsaLIZu-NVEGPcozDLN66LLfco',          // cmis_id master list

  // Leave blank ('') to automatically use the first existing tab in each spreadsheet,
  // or set an exact tab name (e.g. 'Sheet1') if your workbook has multiple tabs.
  EXISTING_STUDENT_TAB: '',
  NEW_STUDENT_TAB: '',
  CMIS_ID_TAB: '',
  SUPPORT_TICKET_TAB: 'Support_Tickets'
};

/**
 * Health check endpoint (non-sensitive status only).
 * Student lookup endpoints are intentionally disabled to prevent PII enumeration.
 */
function doGet(e) {
  try {
    var params = (e && e.parameter) ? e.parameter : {};
    var action = String(params.action || 'health').toLowerCase();
    if (action === 'health') {
      return jsonResponse_({
        ok: true,
        service: 'anudip-student-care-apps-script',
        timestamp: new Date().toISOString()
      });
    }

    return jsonResponse_({ ok: false, error: 'Unsupported action: ' + action }, 400);
  } catch (err) {
    return jsonResponse_({
      ok: false,
      error: err && err.message ? err.message : String(err)
    }, 500);
  }
}

/**
 * Primary webhook receiver for POST requests.
 * Expected eventType values:
 *   - NEW_STUDENT
 *   - EXISTING_STUDENT
 *   - SUPPORT_TICKET
 *
 * Note: Read/validation/CMIS-lookup work runs lock-free so concurrent requests
 * never hit LockService timeouts; only the brief appendRow write uses a short lock.
 */
function doPost(e) {
  try {
    if (!e || !e.postData || !e.postData.contents) {
      return jsonResponse_({ ok: false, error: 'Empty request body' }, 400);
    }

    if (e.postData.contents.length > 65536) {
      return jsonResponse_({ ok: false, error: 'Payload too large' }, 413);
    }

    var payload = JSON.parse(e.postData.contents);
    var authError = verifyWebhookSecret_(payload.secret || '');
    if (authError) return jsonResponse_(authError, 401);

    var eventType = String(payload.eventType || '').trim().toUpperCase();
    if (!eventType) {
      return jsonResponse_({ ok: false, error: 'Missing eventType' }, 400);
    }

    if (eventType === 'NEW_STUDENT') {
      return jsonResponse_(handleNewStudent_(payload));
    }

    if (eventType === 'EXISTING_STUDENT') {
      return jsonResponse_(handleExistingStudent_(payload));
    }

    if (eventType === 'SUPPORT_TICKET') {
      return jsonResponse_(handleSupportTicket_(payload));
    }

    return jsonResponse_({ ok: false, error: 'Unknown eventType: ' + eventType }, 400);
  } catch (err) {
    return jsonResponse_({
      ok: false,
      error: err && err.message ? err.message : String(err)
    }, 500);
  }
}

/**
 * Routes NEW_STUDENT to:
 *   Spreadsheet: Responce_table_For_new_User
 * Deduplicates by Mobile Number (never modifies existing rows).
 */
function handleNewStudent_(payload) {
  var name = sanitizeForSheetCell_(payload.name || '', 120);
  var mobileNumber = normalizeDigits_(payload.mobileNumber || '');
  var pinCode = normalizeDigits_(payload.pinCode || '');
  var state = sanitizeForSheetCell_(payload.state || '', 80);
  var timestamp = sanitizeForSheetCell_(payload.timestamp || new Date().toISOString(), 40);

  if (!name || !mobileNumber || !pinCode || !state) {
    return { ok: false, error: 'Missing required NEW_STUDENT fields' };
  }
  if (!/^[6-9]\d{9}$/.test(mobileNumber)) {
    return { ok: false, error: 'Invalid 10-digit Indian mobile number' };
  }
  if (!/^\d{6}$/.test(pinCode)) {
    return { ok: false, error: 'Invalid 6-digit Pin Code' };
  }

  var sheet = getTargetSheet_(
    CONFIG.NEW_STUDENT_SPREADSHEET_ID,
    CONFIG.NEW_STUDENT_TAB,
    ['Timestamp', 'Name', 'Mobile Number', 'Pin Code', 'State']
  );

  var headers = readHeaders_(sheet);
  var mobileColIdx = findColumnIndex_(headers, [
    'mobilenumber', 'mobile', 'phoneno', 'phone', 'phonenumber', 'contactnumber', 'contact'
  ]);

  if (mobileColIdx !== -1 && sheet.getLastRow() > 1) {
    var existingMobiles = sheet.getRange(2, mobileColIdx + 1, sheet.getLastRow() - 1, 1).getValues();
    for (var i = 0; i < existingMobiles.length; i++) {
      if (normalizeDigits_(existingMobiles[i][0]) === mobileNumber) {
        return {
          ok: true,
          spreadsheet: 'Responce_table_For_new_User',
          sheetName: sheet.getName(),
          duplicate: true,
          action: 'preserved_existing'
        };
      }
    }
  }

  var rowValues = buildRowFromHeaders_(headers, {
    timestamp: timestamp,
    name: name,
    mobileNumber: mobileNumber,
    pinCode: pinCode,
    state: state
  });

  if (payload.dryRun) {
    return {
      ok: true,
      dryRun: true,
      spreadsheet: 'Responce_table_For_new_User',
      sheetName: sheet.getName(),
      headers: headers,
      rowValues: rowValues
    };
  }

  return appendRowWithShortLock_(sheet, mobileColIdx, mobileNumber, normalizeDigits_, rowValues, 'Responce_table_For_new_User');
}

/**
 * Routes EXISTING_STUDENT to:
 *   Spreadsheet: Responce Table
 * Deduplicates by Student ID (never modifies existing student records).
 */
function handleExistingStudent_(payload) {
  var name = sanitizeForSheetCell_(payload.name || '', 120);
  var mobileNumber = normalizeDigits_(payload.mobileNumber || '');
  var studentId = String(payload.studentId || '').trim().toUpperCase();
  var timestamp = sanitizeForSheetCell_(payload.timestamp || new Date().toISOString(), 40);

  if (!name || !studentId) {
    return { ok: false, error: 'Missing required EXISTING_STUDENT fields' };
  }
  if (!/^AF0[A-Z0-9]{2,17}$/.test(studentId)) {
    return { ok: false, error: 'Invalid Student ID format' };
  }
  if (mobileNumber && !/^[6-9]\d{9}$/.test(mobileNumber)) {
    return { ok: false, error: 'Invalid 10-digit Indian mobile number' };
  }

  // Verify Student ID against the official cmis_id spreadsheet
  if (!verifyCmisIdExists_(studentId)) {
    return { ok: false, code: 'INVALID_CMIS_ID', error: 'This is not your ID.' };
  }

  var sheet = getTargetSheet_(
    CONFIG.EXISTING_STUDENT_SPREADSHEET_ID,
    CONFIG.EXISTING_STUDENT_TAB,
    ['Timestamp', 'Name', 'CMIS Register Mobile Number', 'Student ID']
  );

  var headers = readHeaders_(sheet);
  var studentIdColIdx = findColumnIndex_(headers, [
    'studentid', 'student_id', 'af0id', 'id', 'cmisid', 'registrationid'
  ]);

  if (studentIdColIdx !== -1 && sheet.getLastRow() > 1) {
    var existingIds = sheet.getRange(2, studentIdColIdx + 1, sheet.getLastRow() - 1, 1).getValues();
    for (var i = 0; i < existingIds.length; i++) {
      if (String(existingIds[i][0] || '').trim().toUpperCase() === studentId) {
        return {
          ok: true,
          spreadsheet: 'Responce Table',
          sheetName: sheet.getName(),
          duplicate: true,
          action: 'preserved_existing'
        };
      }
    }
  }

  var rowValues = buildRowFromHeaders_(headers, {
    timestamp: timestamp,
    name: name,
    mobileNumber: mobileNumber,
    studentId: studentId
  });

  if (payload.dryRun) {
    return {
      ok: true,
      dryRun: true,
      spreadsheet: 'Responce Table',
      sheetName: sheet.getName(),
      headers: headers,
      rowValues: rowValues
    };
  }

  return appendRowWithShortLock_(
    sheet,
    studentIdColIdx,
    studentId,
    function (v) { return String(v || '').trim().toUpperCase(); },
    rowValues,
    'Responce Table'
  );
}

/**
 * Routes SUPPORT_TICKET to a dedicated Support_Tickets tab inside Responce Table,
 * leaving existing student response tabs untouched.
 */
function handleSupportTicket_(payload) {
  var ticketId = sanitizeForSheetCell_(payload.ticketId || '', 40);
  var studentName = sanitizeForSheetCell_(payload.studentName || '', 120);
  var studentId = payload.studentId ? String(payload.studentId).trim().toUpperCase().slice(0, 20) : '';
  var subject = sanitizeForSheetCell_(payload.subject || '', 200);
  var message = sanitizeForSheetCell_(payload.message || '', 2000);
  var hasAttachment = Boolean(payload.hasAttachment);
  var timestamp = sanitizeForSheetCell_(payload.timestamp || new Date().toISOString(), 40);

  if (!ticketId || !subject || !message) {
    return { ok: false, error: 'Missing required SUPPORT_TICKET fields' };
  }

  var sheet = getTargetSheet_(
    CONFIG.EXISTING_STUDENT_SPREADSHEET_ID,
    CONFIG.SUPPORT_TICKET_TAB,
    ['Timestamp', 'Ticket ID', 'Student Name', 'Student ID', 'Subject', 'Message', 'Has Attachment']
  );

  var headers = readHeaders_(sheet);
  var ticketColIdx = findColumnIndex_(headers, ['ticketid', 'ticket']);
  if (ticketColIdx !== -1 && sheet.getLastRow() > 1) {
    var existingTickets = sheet.getRange(2, ticketColIdx + 1, sheet.getLastRow() - 1, 1).getValues();
    for (var i = 0; i < existingTickets.length; i++) {
      if (String(existingTickets[i][0] || '').trim() === ticketId) {
        return {
          ok: true,
          spreadsheet: 'Responce Table',
          sheetName: sheet.getName(),
          duplicate: true,
          action: 'preserved_existing'
        };
      }
    }
  }

  var rowValues = buildRowFromHeaders_(headers, {
    timestamp: timestamp,
    ticketId: ticketId,
    studentName: studentName,
    name: studentName,
    studentId: studentId,
    subject: subject,
    message: message,
    hasAttachment: hasAttachment ? 'Yes' : 'No'
  });

  return appendRowWithShortLock_(
    sheet,
    ticketColIdx,
    ticketId,
    function (v) { return String(v || '').trim(); },
    rowValues,
    'Responce Table'
  );
}

/**
 * Acquires a brief ScriptLock ONLY for the final tail-check + appendRow write.
 */
function appendRowWithShortLock_(sheet, dedupeColIdx, normalizedKey, normalizerFn, rowValues, spreadsheetLabel) {
  var lock = LockService.getScriptLock();
  lock.waitLock(8000);
  try {
    var lastRow = sheet.getLastRow();
    if (dedupeColIdx !== -1 && lastRow > 1) {
      var tailCount = Math.min(25, lastRow - 1);
      var startRow = lastRow - tailCount + 1;
      var tailValues = sheet.getRange(startRow, dedupeColIdx + 1, tailCount, 1).getValues();
      for (var i = 0; i < tailValues.length; i++) {
        if (normalizerFn(tailValues[i][0]) === normalizedKey) {
          return {
            ok: true,
            spreadsheet: spreadsheetLabel,
            sheetName: sheet.getName(),
            duplicate: true,
            action: 'preserved_existing'
          };
        }
      }
    }
    sheet.appendRow(rowValues);
    return {
      ok: true,
      spreadsheet: spreadsheetLabel,
      sheetName: sheet.getName(),
      duplicate: false,
      action: 'appended'
    };
  } finally {
    try {
      lock.releaseLock();
    } catch (_) {}
  }
}

/**
 * Verifies whether the given Student ID exists in the official cmis_id spreadsheet.
 * Uses 64-bucket CacheService caching (30-min TTL) + batch getValues() fallback so
 * lookups across 48,000+ rows return in milliseconds without holding any lock.
 */
function verifyCmisIdExists_(studentId) {
  var normalizedId = String(studentId || '').trim().toUpperCase();
  if (!normalizedId) return false;

  var NUM_BUCKETS = 64;
  var bucketIdx = cmisHashBucket_(normalizedId, NUM_BUCKETS);
  var cache = CacheService.getScriptCache();

  try {
    if (cache.get('cmis_v1_ready') === '1') {
      var cachedBucket = cache.get('cmis_v1_b_' + bucketIdx);
      if (cachedBucket !== null) {
        return cachedBucket.indexOf('|' + normalizedId + '|') !== -1;
      }
    }
  } catch (_) {}

  var ss = SpreadsheetApp.openById(CONFIG.CMIS_ID_SPREADSHEET_ID);
  var sheet = CONFIG.CMIS_ID_TAB
    ? ss.getSheetByName(CONFIG.CMIS_ID_TAB)
    : ss.getSheets()[0];
  if (!sheet || sheet.getLastRow() <= 1) return false;

  var headers = readHeaders_(sheet);
  var idCol = findColumnIndex_(headers, ['cmisid', 'cmis_id', 'studentid', 'student_id', 'id']);
  if (idCol === -1) idCol = 0;

  var rawIds = sheet.getRange(2, idCol + 1, sheet.getLastRow() - 1, 1).getValues();
  var buckets = [];
  for (var b = 0; b < NUM_BUCKETS; b++) {
    buckets.push([]);
  }

  var found = false;
  for (var i = 0; i < rawIds.length; i++) {
    var val = String(rawIds[i][0] || '').trim().toUpperCase();
    if (!val) continue;
    if (val === normalizedId) found = true;
    buckets[cmisHashBucket_(val, NUM_BUCKETS)].push(val);
  }

  try {
    var toStore = { cmis_v1_ready: '1' };
    for (var k = 0; k < NUM_BUCKETS; k++) {
      toStore['cmis_v1_b_' + k] = '|' + buckets[k].join('|') + '|';
    }
    cache.putAll(toStore, 600);
  } catch (_) {}

  return found;
}

function cmisHashBucket_(str, numBuckets) {
  var h = 5381;
  for (var i = 0; i < str.length; i++) {
    h = (h * 31 + str.charCodeAt(i)) >>> 0;
  }
  return h % numBuckets;
}

/**
 * Read-only lookup inside Responce Table by Student ID.
 */
function findExistingStudentById_(studentId) {
  var ss = SpreadsheetApp.openById(CONFIG.EXISTING_STUDENT_SPREADSHEET_ID);
  var sheet = CONFIG.EXISTING_STUDENT_TAB
    ? ss.getSheetByName(CONFIG.EXISTING_STUDENT_TAB)
    : ss.getSheets()[0];
  if (!sheet || sheet.getLastRow() <= 1) return null;

  var headers = readHeaders_(sheet);
  var idCol = findColumnIndex_(headers, ['studentid', 'student_id', 'af0id', 'id', 'cmisid']);
  if (idCol === -1) return null;

  var data = sheet.getDataRange().getValues();
  for (var r = 1; r < data.length; r++) {
    if (String(data[r][idCol] || '').trim().toUpperCase() === studentId) {
      var obj = {};
      for (var c = 0; c < headers.length; c++) {
        obj[headers[c]] = data[r][c];
      }
      return obj;
    }
  }
  return null;
}

// ---- Sheet & Header Helpers ----

function getTargetSheet_(spreadsheetId, tabName, defaultHeadersIfEmpty) {
  var ss = SpreadsheetApp.openById(spreadsheetId);
  var sheet = tabName ? ss.getSheetByName(tabName) : ss.getSheets()[0];

  if (!sheet && tabName) {
    sheet = ss.insertSheet(tabName);
  }
  if (!sheet) {
    throw new Error('Target sheet tab not found in spreadsheet: ' + spreadsheetId);
  }

  // Only initialize headers if the sheet is completely blank
  if (sheet.getLastRow() === 0 && defaultHeadersIfEmpty && defaultHeadersIfEmpty.length > 0) {
    sheet.appendRow(defaultHeadersIfEmpty);
  }
  return sheet;
}

function readHeaders_(sheet) {
  var lastCol = sheet.getLastColumn();
  if (lastCol === 0) return [];
  return sheet.getRange(1, 1, 1, lastCol).getValues()[0].map(function (h) {
    return String(h || '').trim();
  });
}

function normalizeHeader_(header) {
  return String(header || '').toLowerCase().replace(/[^a-z0-9]/g, '');
}

function findColumnIndex_(headers, aliases) {
  for (var i = 0; i < headers.length; i++) {
    var norm = normalizeHeader_(headers[i]);
    if (aliases.indexOf(norm) !== -1) {
      return i;
    }
  }
  return -1;
}

function buildRowFromHeaders_(headers, data) {
  return headers.map(function (header) {
    var norm = normalizeHeader_(header);
    if (norm === 'timestamp' || norm === 'date' || norm === 'createdat' || norm === 'submittedat' || norm === 'time') {
      return data.timestamp || '';
    }
    if (norm === 'name' || norm === 'studentname' || norm === 'fullname') {
      return data.name || data.studentName || '';
    }
    if (norm === 'studentid' || norm === 'af0id' || norm === 'cmisid' || norm === 'registrationid' || norm === 'id') {
      return data.studentId || '';
    }
    if (
      norm === 'mobilenumber' ||
      norm === 'mobile' ||
      norm === 'phoneno' ||
      norm === 'phone' ||
      norm === 'phonenumber' ||
      norm === 'contactnumber' ||
      norm === 'cmisregistermobilenumber' ||
      norm === 'cmisregistermobilenumberoptional' ||
      norm === 'cmismobile'
    ) {
      return data.mobileNumber || '';
    }
    if (norm === 'pincode' || norm === 'pin' || norm === 'postalcode' || norm === 'zipcode') {
      return data.pinCode || '';
    }
    if (norm === 'state') {
      return data.state || '';
    }
    if (norm === 'ticketid' || norm === 'ticket') {
      return data.ticketId || '';
    }
    if (norm === 'subject') {
      return data.subject || '';
    }
    if (norm === 'message' || norm === 'query' || norm === 'description' || norm === 'issue') {
      return data.message || '';
    }
    if (norm === 'hasattachment' || norm === 'attachment') {
      return data.hasAttachment || '';
    }
    return '';
  });
}

function sanitizeForSheetCell_(val, maxLen) {
  var str = String(val || '').replace(/[\x00-\x08\x0B\x0C\x0E-\x1F\x7F]/g, '').trim();
  if (maxLen && str.length > maxLen) {
    str = str.slice(0, maxLen);
  }
  if (!str) return '';
  var first = str.charAt(0);
  if (first === '=' || first === '+' || first === '-' || first === '@' || first === '\t' || first === '\r') {
    return "'" + str;
  }
  return str;
}

function normalizeDigits_(val) {
  return String(val || '').replace(/\D/g, '');
}

function constantTimeEquals_(a, b) {
  var strA = String(a || '');
  var strB = String(b || '');
  var maxLen = Math.max(strA.length, strB.length);
  var diff = strA.length ^ strB.length;
  for (var i = 0; i < maxLen; i++) {
    var ca = i < strA.length ? strA.charCodeAt(i) : 0;
    var cb = i < strB.length ? strB.charCodeAt(i) : 0;
    diff |= (ca ^ cb);
  }
  return diff === 0;
}

function verifyWebhookSecret_(providedSecret) {
  var expected = PropertiesService.getScriptProperties().getProperty('WEBHOOK_SECRET');
  if (!expected) return null; // Not set yet -> allow until configured
  if (!constantTimeEquals_(providedSecret, expected)) {
    return { ok: false, error: 'Unauthorized webhook secret' };
  }
  return null;
}

function jsonResponse_(obj, _statusCode) {
  return ContentService
    .createTextOutput(JSON.stringify(obj))
    .setMimeType(ContentService.MimeType.JSON);
}
