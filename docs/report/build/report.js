// Builds docs/report/Ember_Report.docx to the CS F213 report rules:
// Times New Roman, 12 pt text, 14 pt headings, 1.15 line spacing, diagrams and screenshots.
// Run from this folder: npm install, then node report.js. export_pdf.py fills the contents page and makes the PDF.
const fs = require('fs');
const path = require('path');
const {
  Document, Packer, Paragraph, TextRun, HeadingLevel, AlignmentType, ImageRun, Table, TableRow, TableCell,
  WidthType, ShadingType, BorderStyle, Footer, Header, PageNumber, LevelFormat, TableOfContents, TabStopType,
  VerticalAlign, PageOrientation,
} = require('docx');

const ROOT = path.resolve(__dirname, '..', '..', '..');
// EDITION=print: the copy for printing (portrait A4 only, black and white). Otherwise the PDF to upload (colour, landscape diagrams).
const PRINT = process.env.EDITION === 'print';
const PAGE_W = 11906, PAGE_H = 16838; // A4
const OUT = path.join(ROOT, 'docs', 'report', PRINT ? 'Ember_Report_Print.docx' : 'Ember_Report.docx');
const FIG = PRINT ? 'docs/report/figures-bw/' : 'docs/report/figures/';
const ACCENT = PRINT ? '333333' : '8A3A12', RULE = PRINT ? '999999' : 'BFA88C';
const HEAD_FILL = PRINT ? 'E8E8E8' : 'F1E6D6', CODE_FILL = PRINT ? 'F2F2F2' : 'F6F2EC';
const L_MARGIN = 1000, L_TEXT_W = PAGE_H - 2 * L_MARGIN;
const FONT = 'Times New Roman';
const SANS = 'Arial'; // cover only
const M_LEFT = 1600, M_RIGHT = 1300, M_TOP = 1300, M_BOTTOM = 1300;
const TEXT_W = PAGE_W - M_LEFT - M_RIGHT;
const PX = (twips) => Math.floor(twips / 15); // twips to pixels at 96 dpi

// ---------- helpers ----------
const run = (text, o = {}) => new TextRun({ text, font: FONT, ...o });
const rich = (parts) => parts.map((x) => (typeof x === 'string' ? run(x) : run(x[0], x[1])));
const p = (text, o = {}) => new Paragraph({ children: typeof text === 'string' ? [run(text)] : rich(text),
  spacing: { after: 140 }, alignment: AlignmentType.JUSTIFIED, ...o });
const h1 = (text, newPage = true) => new Paragraph({ heading: HeadingLevel.HEADING_1, pageBreakBefore: newPage, children: [run(text)],
  border: { bottom: { style: BorderStyle.SINGLE, size: 12, color: ACCENT, space: 4 } } });
const h2 = (text) => new Paragraph({ heading: HeadingLevel.HEADING_2, children: [run(text)] });
const bullet = (text) => new Paragraph({ numbering: { reference: 'bullets', level: 0 }, spacing: { after: 60 },
  alignment: AlignmentType.LEFT, children: typeof text === 'string' ? [run(text)] : rich(text) });
const code = (lines) => lines.split('\n').map((line, i, all) => new Paragraph({
  spacing: { after: i === all.length - 1 ? 200 : 0, before: i === 0 ? 80 : 0, line: 240 },
  shading: { type: ShadingType.CLEAR, fill: CODE_FILL, color: 'auto' },
  border: { left: { style: BorderStyle.SINGLE, size: 18, color: ACCENT, space: 8 } },
  indent: { left: 240, right: 120 }, keepLines: true, keepNext: i < all.length - 1,
  children: [new TextRun({ text: line || ' ', font: 'Consolas', size: 18 })],
}));

function imageSize(file) {
  const d = fs.readFileSync(file);
  if (d[0] === 0x89) return [d.readUInt32BE(16), d.readUInt32BE(20)];
  for (let i = 2; i < d.length;) {
    const marker = d[i + 1], len = d.readUInt16BE(i + 2);
    if (marker >= 0xC0 && marker <= 0xC3) return [d.readUInt16BE(i + 7), d.readUInt16BE(i + 5)];
    i += 2 + len;
  }
  throw new Error('cannot read image size: ' + file);
}
const image = (file, maxW, maxH) => {
  const full = path.join(ROOT, file);
  const [w, h] = imageSize(full);
  const width = Math.round(Math.min(maxW, maxH * w / h)), height = Math.round(h * width / w);
  return new ImageRun({ type: file.endsWith('.png') ? 'png' : 'jpg', data: fs.readFileSync(full), transformation: { width, height },
    altText: { title: path.basename(file), description: path.basename(file), name: path.basename(file) } });
};
let figureNo = 0;
const caption = (text) => { figureNo++; return new Paragraph({ alignment: AlignmentType.CENTER, spacing: { before: 60, after: 240 },
  children: [run('Figure ' + figureNo + '. ', { bold: true, size: 22 }), run(text, { italics: true, size: 22 })] }); };
function figure(file, text, maxW = PX(TEXT_W), maxH = 560) {
  return [new Paragraph({ alignment: AlignmentType.CENTER, spacing: { before: 120, after: 0 }, keepNext: true, children: [image(file, maxW, maxH)] }),
    caption(text)];
}
// two pictures next to each other, each with its own number
const NONE = { style: BorderStyle.NONE, size: 0, color: 'FFFFFF' };
const NOB = { top: NONE, bottom: NONE, left: NONE, right: NONE, insideHorizontal: NONE, insideVertical: NONE };
function pair(a, b, maxH = 470) {
  const half = Math.floor(TEXT_W / 2);
  const cell = ([file, text]) => new TableCell({ width: { size: half, type: WidthType.DXA }, borders: NOB, verticalAlign: VerticalAlign.BOTTOM,
    children: [new Paragraph({ alignment: AlignmentType.CENTER, children: [image(file, PX(half) - 16, maxH)] }), caption(text)] });
  return [new Table({ width: { size: TEXT_W, type: WidthType.DXA }, columnWidths: [half, TEXT_W - half], borders: NOB,
    rows: [new TableRow({ cantSplit: true, children: [cell(a), cell(b)] })] }), new Paragraph({ spacing: { after: 60 }, children: [] })];
}
// a wide diagram turned a quarter left on its own portrait page, so it fills A4 and stays readable in print
const wide = (file, text) => ({ wide: PRINT ? figure(file.replace('.png', '-portrait.png'), text, PX(TEXT_W), 860)
  : figure(file, text, PX(L_TEXT_W), 560) });

let tableNo = 0;
const line_ = (size, color) => ({ style: BorderStyle.SINGLE, size, color });
const GRID = { top: line_(12, ACCENT), bottom: line_(12, ACCENT), left: NONE, right: NONE, insideHorizontal: line_(4, RULE), insideVertical: NONE };
function table(headers, rows, widths, title) {
  const total = widths.reduce((a, c) => a + c, 0);
  const scaled = widths.map((x) => Math.round(x * TEXT_W / total));
  scaled[scaled.length - 1] += TEXT_W - scaled.reduce((a, c) => a + c, 0);
  const cell = (text, i, head) => new TableCell({ width: { size: scaled[i], type: WidthType.DXA },
    shading: head ? { type: ShadingType.CLEAR, fill: HEAD_FILL, color: 'auto' } : undefined,
    borders: head ? { bottom: line_(8, ACCENT) } : undefined,
    margins: { top: 60, bottom: 60, left: 100, right: 100 },
    children: [new Paragraph({ spacing: { after: 0, line: 252 }, children: [run(text, { bold: head, size: 22 })] })] });
  tableNo++;
  return [
    new Paragraph({ spacing: { before: 160, after: 80 }, keepNext: true, children: [run('Table ' + tableNo + '. ', { bold: true, size: 22 }), run(title, { italics: true, size: 22 })] }),
    new Table({ width: { size: TEXT_W, type: WidthType.DXA }, columnWidths: scaled, borders: GRID,
      rows: [new TableRow({ tableHeader: true, children: headers.map((x, i) => cell(x, i, true)) }),
        ...rows.map((r) => new TableRow({ cantSplit: true, children: r.map((x, i) => cell(x, i, false)) }))] }),
    new Paragraph({ spacing: { after: 120 }, children: [] }),
  ];
}

// ---------- cover (Ember colours: night brown, amber, ember orange) ----------
const sans = (text, o = {}) => new TextRun({ text, font: SANS, ...o });
const line = (children, o = {}) => new Paragraph({ children: Array.isArray(children) ? children : [children], ...o });
const label = (text, before = 260) => line(sans(text, { size: 15, color: '6B6B6B', characterSpacing: 10 }), { spacing: { before, after: 40 } });
const team = [
  ['Chaitanya Chowdary Kommareddi', '2025A7PS0132U'],
  ['Arif Rehman Fazil Rahman Sabeena', '2025A7PS0487U'],
  ['Ayman Khan', '2025A7PS0479U'],
  ['Gautham Anilkumar Shyni', '2025A7PS0119U'],
  ['Aman Anoop', '2025ADPS0247U'],
  ['Ashwin Sreekar Challa', '2025A7PS0455U'],
];
const band = new Table({
  width: { size: TEXT_W, type: WidthType.DXA }, columnWidths: [TEXT_W],
  borders: { top: NONE, left: NONE, right: NONE, insideHorizontal: NONE, insideVertical: NONE,
    bottom: { style: BorderStyle.SINGLE, size: 36, color: 'FF6A1A' } },
  rows: [new TableRow({ children: [new TableCell({
    width: { size: TEXT_W, type: WidthType.DXA }, shading: { type: ShadingType.CLEAR, fill: '1B1109', color: 'auto' },
    borders: { top: NONE, left: NONE, right: NONE, bottom: { style: BorderStyle.SINGLE, size: 36, color: 'FF6A1A' } },
    margins: { top: 620, bottom: 620, left: 560, right: 560 },
    children: [
      line(sans('BITS PILANI, DUBAI CAMPUS  ·  CS F213 OBJECT ORIENTED PROGRAMMING', { size: 16, bold: true, color: 'D9A066', characterSpacing: 10 }), { spacing: { after: 420 } }),
      line(sans('Ember', { size: 80, bold: true, color: 'FFB347' }), { spacing: { after: 220 } }),
      line(run('A chat app and campus feed written in Java. It runs in a browser, on a phone and as a Swing desktop app, all signed in to the same account.',
        { size: 26, italics: true, color: 'EBD9C0' }), { spacing: { after: 0, line: 300 } }),
    ] })] })],
});
const cover = [
  new Paragraph({ spacing: { before: 400, after: 0 }, children: [] }),
  band,
  line(sans('PROJECT REPORT  ·  FIRST SEMESTER 2026–27', { size: 18, bold: true, color: 'B5470F' }), { spacing: { before: 480, after: 80 } }),
  label('SUBMITTED BY', 240),
  new Table({ width: { size: TEXT_W, type: WidthType.DXA }, columnWidths: [Math.round(TEXT_W * 0.62), TEXT_W - Math.round(TEXT_W * 0.62)], borders: NOB,
    rows: team.map(([n, id]) => new TableRow({ children: [n, id].map((t, i) => new TableCell({ borders: NOB, margins: { left: 0, right: 0, top: 0, bottom: 0 },
      width: { size: i ? TEXT_W - Math.round(TEXT_W * 0.62) : Math.round(TEXT_W * 0.62), type: WidthType.DXA },
      children: [line(sans(t, { size: 21, bold: i === 0, color: '1E1E1E' }), { spacing: { after: 70 } })] })) })) }),
  label('SUBMITTED TO'),
  line(sans('Prof. Mithun', { size: 24, bold: true, color: '1E1E1E' })),
  label('DATE OF SUBMISSION'),
  line(sans('3 December 2026', { size: 24, bold: true, color: '1E1E1E' })),
  label('PROJECT LINKS'),
  line([sans('Live site  ', { size: 19, color: '6B6B6B' }), sans('ember.pokedb.site', { size: 19, color: '1E1E1E' }),
    sans('      Code  ', { size: 19, color: '6B6B6B' }), sans('github.com/POKEDB10/Ember', { size: 19, color: '1E1E1E' })]),
  new Paragraph({ alignment: AlignmentType.RIGHT, spacing: { before: 200, after: 60 }, children: [image('docs/report/figures/bits-logo.png', 112, 120)] }),
  line(sans('BITS Pilani, Dubai Campus, Dubai International Academic City, U.A.E.', { size: 15, color: '6B6B6B' })),
];

// ---------- body ----------
const tests = [
  ['Protocol and passwords', 'Frame encoding, bad magic numbers and oversized frames refused before reading, PBKDF2 hashing, input checks, a real TLS 1.3 round trip', '6'],
  ['Messaging', 'Send and deliver, offline messages arriving once, the local outbox, group receipts, replies and reactions, 15-second messages, search (Arabic too)', '7'],
  ['Website and devices', 'Two devices on one account, the desktop app over WebSocket, compressed traffic, signed media links and byte ranges, video checks, Web Push', '6'],
  ['Storage and recovery', 'Log replay after a restart, torn and corrupted log tails, snapshots, rebuilding a wiped server from the encrypted copy', '6'],
  ['Abuse protection', 'Account lockout, the cap on parallel password checks, message flood limit, fake image files', '5'],
  ['Social features', 'Posts, likes, comments, private profiles, blocking, reports, stories expiring, owners deleting posts and stories, admin queue, demo data', '8'],
  ['Accounts and encryption', 'Encrypted chats (tampering and impostors refused), the account key backup, email codes, the SMTP client, sign-up and reset by email', '5'],
  ['Calls', 'Ringing and the encrypted relay, voice codecs, resampler, jitter buffer, device unplugging, the calls v2 flag, hand-off races, speaker mode', '9'],
  ['Desktop interface', 'Theme colours, wrapped message bubbles, notifications on the Swing thread', '1'],
];

const body = [
  new Paragraph({ spacing: { after: 200 }, children: [run('Contents', { bold: true, size: 28 })] }),
  new TableOfContents('Contents', { hyperlink: true, headingStyleRange: '1-2' }),

  h1('Abstract'),
  p(`Ember is a messaging app with a small campus social feed, built for CS F213. We wanted one account to work the same way on a laptop browser, a phone and a Swing desktop app, with every message showing up on all of them at once. The Java server speaks its own binary protocol over TLS or a WebSocket, saves every change to a write-ahead log and keeps an encrypted copy of that log in cloud storage. Users get direct and group chats, polls, photo and video posts, stories, voice and video calls, and sign-in by username or email with password reset through an emailed code. Message text and calls are end-to-end encrypted. The code uses inheritance, abstract classes, interfaces, generics, custom exceptions, threads, file handling, collections and Swing. It needs nothing beyond the JDK, and 53 automated tests check it.`),

  h1('1 Introduction', false),
  h2('1.1 Background and motivation'),
  p(`Most of us use three or four apps for college: one for the class group, one for lab partners and one to see what is happening on campus. We also switch between a phone and a laptop all day. For the OOP project we wanted to build something we would actually use, and something big enough that the course topics would come up naturally.`),
  p(`A messenger fit well. It needs a clear class design (users, messages, groups, posts), many things happen at the same time so it needs threads, networks fail so exceptions matter, messages must survive a restart so it needs file handling, and it needs a GUI. It also gave us an excuse to learn how real chat apps work underneath, which we had wondered about for a while.`),
  p(`The project grew in steps. It started as a desktop messenger running on one laptop. Then we added the Campus Pulse feed, then a website so the same account works from a phone, and finally calls and hosting.`),
  h2('1.2 Objectives'),
  bullet('One account signed in on several devices at once, all showing the same chats live.'),
  bullet('Two clients, a Swing desktop app and a website, following exactly the same server rules.'),
  bullet('Use the CS F213 topics where they solve a real problem, in code each of us can explain in the viva.'),
  bullet('Keep accounts and messages safe: encrypted connections, hashed passwords, permission checks on every request, and end-to-end encrypted chats.'),
  bullet('Never lose a confirmed message, even if the server crashes or its disk is wiped.'),
  h2('1.3 Scope'),
  p(`Ember is written in Java 17 with only the standard JDK. The website is plain HTML, CSS and JavaScript. The project covers direct and group chat, the Campus Pulse feed, profiles and moderation, statuses and notifications, voice and video calls, email sign-in and recovery, and hosting. Screen sharing, call recording, file attachments other than pictures and short videos, and native phone apps are not part of this version.`),

  h1('2 System Analysis and Design'),
  h2('2.1 Requirements'),
  p('We wrote each requirement as something we could test. Table 1 lists what a user can do and Table 2 how well the system has to do it.'),
  ...table(['ID', 'Functional requirement'], [
    ['F1', 'Register with an email confirmed by a 6-digit code, log in with the username or email, reset a forgotten password by email code.'],
    ['F2', 'Stay logged in on several devices at once; every device shows the same chats and can read the same encrypted messages.'],
    ['F3', 'Send direct and group messages live, with sent, delivered and read ticks.'],
    ['F4', 'Reply to, react to, copy, edit, delete, pin and star messages; search inside a chat; send messages that vanish after 15 s.'],
    ['F5', 'Create groups, add members and run polls.'],
    ['F6', 'Set a status (online, away, do not disturb, invisible) and get notifications even when the website is closed.'],
    ['F7', 'Share photo and video posts and 24-hour stories; like and comment; delete your own posts and stories.'],
    ['F8', 'Edit a profile, make it private, follow, block and report; administrators review reports and unlock accounts.'],
    ['F9', 'Make one-to-one and group voice and video calls; raise a hand; move a desktop voice call to the website to add video.'],
  ], [8, 92], 'Functional requirements'),
  ...table(['Quality', 'What we required'], [
    ['Security', 'TLS 1.3 or HTTPS on every connection, PBKDF2 password hashing (600,000 rounds), a permission check on every request, end-to-end encrypted chats and calls, email stored only as a keyed hash.'],
    ['Reliability', 'Every change is written to a checksummed log before it is confirmed; an encrypted copy goes off the server every 2 seconds.'],
    ['Performance', 'Idle server at about 64 MB of memory (measured on a laptop); compressed traffic; call quality that follows the connection.'],
    ['Usability', 'Works on phone and desktop screens, with the keyboard alone, and with readable contrast in all seven themes.'],
    ['Portability', 'Plain Java 17 bytecode and standard web pages: Windows, Linux, macOS, Android and iOS browsers.'],
  ], [18, 82], 'Non-functional requirements'),

  h2('2.2 Use case diagram'),
  p(`Figure 1 shows who uses the system. A student can use every messaging and social feature; an administrator is a student with two extra powers. Two outside systems take part: browser push services, which deliver notifications, and rootz.so, which stores the encrypted backup. Every use case that touches a stored object goes through the server's permission check.`),
  ...figure(FIG + 'fig1-use-case.png', 'Use case diagram', PX(TEXT_W), 340),

  h2('2.3 Architecture'),
  ...figure(FIG + 'fig2-deployment.png', 'Architecture and deployment', PX(TEXT_W), 300),
  p(`Every client talks to one server (Figure 2). A browser loads the website and opens a WebSocket; the desktop app uses the same WebSocket when given the site address, or a direct TLS socket on a local network. The same binary frames travel either way, so one set of rules covers every device. Each frame has an 18-byte header (a magic number, version, opcode, request id and length) and a payload of key=value lines. The server reads the length first and refuses anything over the limit before allocating memory: 4 KB before login and 25 MB after. We never use Java serialization on data from the network.`),
  p(`The server can run on Render's free plan, which wipes its disk on every restart, so the disk is only a cache and the real copy lives encrypted on rootz.so. For the demo we run the same server on a laptop and publish it at ember.pokedb.site through a Cloudflare tunnel.`),

  h2('2.4 Class diagrams'),
  p(`The program has well over a hundred classes, so we drew two diagrams with only the parts that matter for the design (Figures 3 and 4, ${PRINT ? 'each on its own page after Section 2.5, turned sideways to fit A4' : 'on landscape pages after Section 2.5'}).`),
  p(`On the server, EmberServer creates one ConnectionHandler (a member inner class) per connected device and keeps a map from each user to all of that user's connections, which is what makes multi-device delivery work. StorageEngine is an interface with two implementations: InMemoryStorageEngine for the tests and WalStorageEngine, which logs each change to a file and holds an InMemoryStorageEngine inside it for reads. WalStorageEngine can be given a StorageReplica (the Strategy pattern); BlobStoreReplica encrypts records and uploads them through the BlobStore interface, which RootzBlobStore implements.`),
  p(`On the client, ClientController only knows the ServerLink interface, so the same Swing app works over a TLS socket or a WebSocket and the choice is made at run time. ClientStateModel notifies the Swing panels through ClientModelListener (the Observer pattern). The lower part of Figure 4 shows our checked exception hierarchy, which starts at EmberException.`),
  h2('2.5 Sequence diagram'),
  p(`Figure 5 (after the class diagrams) follows one message from Alice to Bob. Alice's browser sends a CMD_MSG_SEND frame; the connection handler stores it (which gives it a sequence number), acknowledges it to Alice and delivers it to every device Bob has online. When Bob opens the chat his device sends a READ receipt and Alice sees two ticks. If Bob has no device online, the server sends an encrypted push notification instead. Every two seconds a background thread uploads the newest log records to rootz.so.`),
  wide(FIG + 'fig3-server-classes.png', 'Server class diagram'),
  wide(FIG + 'fig4-client-classes.png', 'Client class diagram, with the exception hierarchy'),
  wide(FIG + 'fig5-sequence.png', 'Sequence diagram: sending one message'),

  h1('3 Implementation'),
  h2('3.1 Code modules'),
  p(`The code is split into packages by job (Table 3). Code shared by the client and the server lives under edu.ember.common, so both sides use the same protocol and model classes. In total there are 127 Java files with about 20,100 lines (tests included) and about 3,950 lines of website code.`),
  ...table(['Package', 'What it holds'], [
    ['edu.ember.common', 'Model classes (Message, GroupChat, SocialPost, records such as UserRecord), the frame protocol, the exception hierarchy, password hashing, input and file checks, and E2eCrypto.'],
    ['edu.ember.server', 'EmberServer and ConnectionHandler, the services (auth, groups, feed), CallRegistry, the WebSocket gateway, Web Push, email codes and the SMTP mailer.'],
    ['edu.ember.server.storage', 'StorageEngine and its two implementations, the write-ahead log, and the encrypted off-server replica.'],
    ['edu.ember.client', 'ClientController, ServerLink, the sender and receiver threads, the local outbox, reconnecting, and CallSession.'],
    ['edu.ember.client.ui', 'The Swing panels, dialogs, themes and notifications.'],
    ['edu.ember.tools', 'Demo data, an attack simulator, a stress harness and a backup check.'],
  ], [28, 72], 'Packages'),

  h2('3.2 Object-oriented concepts used'),
  p('Table 4 maps the course topics to the places we used them. We only used a concept where it solved a real problem: the two storage engines exist because the tests need a store that never touches the disk.'),
  ...table(['Course topic', 'Where it appears'], [
    ['Classes, constructors, static, final', 'Every model class; constants in WireOpcodes; overloaded constructors in Message and EmberServer.'],
    ['Encapsulation', 'Message keeps its fields private behind synchronized getters and setters; stored data is reachable only through StorageEngine.'],
    ['Inheritance and overriding', 'Thread subclasses override run(); Swing panels extend JPanel; all our exceptions extend EmberException.'],
    ['Abstract classes', 'QualityPolicy defines what a call quality mode must answer; DataSaver, Auto and Max fill it in.'],
    ['Interfaces', 'StorageEngine, StorageReplica, BlobStore, ServerLink, PasswordHasher, ClientModelListener, AudioCodec and Mailer, some with default methods.'],
    ['Polymorphism', 'ClientController runs over TlsLink or WebSocketLink; WalStorageEngine works with any StorageReplica.'],
    ['Generics', 'CallRegistry<D> works for any device type, so tests can drive it without sockets.'],
    ['Inner classes and lambdas', 'ConnectionHandler is an inner class, ServerLink.TlsLink is nested; lambdas for callbacks, thread factories and the test mailer.'],
    ['Exception handling', 'Checked exceptions become protocol error codes; try-with-resources closes sockets and files.'],
    ['Collections', 'ArrayList, LinkedList (the send queue), HashMap, ConcurrentHashMap (devices per user), TreeMap (jitter buffer).'],
    ['Threads', 'One thread per connection, wait/notifyAll in the send queue, synchronized storage, a scheduled executor for backups.'],
    ['File handling', 'Log records written through FileChannel with CRC32 checksums, GZIP snapshots, image and video files, settings in .properties files.'],
    ['GUI and events', 'Swing panels, ActionListener, key bindings, SwingWorker, system tray notifications.'],
    ['Design patterns', 'Observer, Strategy, Adapter, Builder (WireFrame), Factory (FrameFactory), Facade (ClientController).'],
  ], [30, 70], 'Course topics and where they are used'),

  h2('3.3 Some of the code'),
  p(`Every error the application raises extends one checked exception. The server catches the parent type once and turns each subclass into an error code the client understands, so a new kind of error is one new subclass and one line here:`),
  ...code(`public class EmberException extends Exception {
    public EmberException(String message) { super(message); }
}
public final class AuthorizationException extends EmberException { ... }

} catch (EmberException exception) {
    String code = exception instanceof AuthenticationLockedException ? "423"
            : exception instanceof AuthorizationException ? "403"
            : exception instanceof RateLimitedException ? "429"
            : exception instanceof AuthenticationException ? "401"
            : exception instanceof ResourceNotFoundException ? "404" : "400";
    sendError(frame.correlationId(), code, exception.getMessage());
}`),
  p(`The desktop app does not care how it reaches the server. ClientController receives some ServerLink, and two static factory methods decide which class it gets. This is how one Swing app works on a local network and against the hosted website:`),
  ...code(`public interface ServerLink extends Closeable {
    InputStream input() throws IOException;
    OutputStream output() throws IOException;
    boolean isClosed();
    static ServerLink tls(String host, int port, Path trust, char[] pw) { ... }
    static ServerLink webSocket(String address) { ... }
}`),
  p(`Messages typed in the GUI go into a queue, and a separate thread writes them to the network so the window never freezes. It is the producer-consumer problem from the lectures: the sender waits while the queue is empty and is woken when something is added.`),
  ...code(`private WireFrame nextFrame() {
    synchronized (queueLock) {
        while (queue.isEmpty() && running) {
            try {
                queueLock.wait();          // enqueue() calls notifyAll()
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                running = false;
            }
        }
        return queue.isEmpty() ? null : queue.removeFirst();
    }
}`),

  h2('3.4 Saving and recovery'),
  p(`WalStorageEngine appends every change to a log file as a record with its length and a CRC32 checksum, and replays the log when the server starts. If the server crashed halfway through writing the last record, its checksum does not match and only that record is dropped. When the log gets large it is compacted into a GZIP snapshot. With the replica switched on, new records are also compressed, encrypted with AES-256-GCM and uploaded every two seconds; a wiped server downloads the newest snapshot and the logs after it and rebuilds itself. If the key is wrong it refuses to start rather than overwrite the good copy with an empty one.`),

  h2('3.5 Several devices and encrypted chats'),
  p(`For each user the server keeps the set of connections currently signed in, and a new message goes to every device of everyone in the chat, including the sender's other devices. Each change gets a revision number, so a returning browser downloads only what changed since its last visit and shows saved chats straight away.`),
  p(`Message text is encrypted on the sending device. A fresh key encrypts the text with AES-256-GCM, and that key is wrapped for every device in the chat using ECDH on the P-256 curve and HKDF, so the server stores only ciphertext. At first every browser had its own key pair, and a user who signed in on a second browser found older messages marked unreadable. We changed this to one key pair per account. The first device seals the private key with a key derived from the password (PBKDF2, 600,000 rounds) and stores only that sealed copy on the server; every later sign-in opens it, in the browser or in the desktop app. One limit is worth saying plainly: the server sees the password at sign-in, so this protects against a stolen database but not against a dishonest server operator.`),

  h2('3.6 Accounts and security'),
  p(`Sign-up asks for an email and a 6-digit code sent to it, and "Forgot password?" sets a new password with a fresh code, which also signs out every other device. A code works once, for ten minutes, with five guesses. The server never stores the address itself, only an HMAC-SHA256 of it, and its answers never reveal whether an address has an account. Mail goes out through a small SMTP client we wrote on top of the JDK's TLS sockets. Passwords are hashed with salted PBKDF2-HMAC-SHA256, five wrong attempts lock an account, and every request that names a message, group, post, story or call is checked against the user's rights. Pictures are checked by their file signature and size before decoding and then re-encoded; videos must really be MP4 or WebM, judged by their first bytes.`),

  h2('3.7 Voice and video calls'),
  p(`A call can start from any chat, with up to eight people. The browsers first try to connect directly with WebRTC, which gives the lowest delay. If that fails within about six seconds, if more than four people join, or if a desktop app is in the call, the call moves to a relay: the encrypted audio and video travel inside the same HTTPS WebSocket the website already uses, so it works on networks that block calling apps. Every pair of people agrees a fresh key and both screens show a safety code; the server forwards packets it cannot read. Java has no WebRTC or camera access, so the desktop app joins with voice only and can hand a call over to the website to add video.`),
  p(`Our demo site goes through a Cloudflare tunnel, and testers reported relayed video arriving 5 to 10 seconds late. The tunnel buffers data, so the sender's own socket never looks busy. We reproduced it with a small proxy we wrote that limits bandwidth and holds a 4 MB buffer. The fix watches the relay's ping time: anything above the call's best round trip is time spent waiting in a queue, and past 400 ms the sender pauses video, keeps voice going, and resumes at a lower quality once the queue has emptied. Table 5 shows the effect when the link drops from 800 to 200 kbit/s for 50 seconds. The cost is that video stays paused while the link is that slow.`),
  ...table(['Round trip while the link was slow', 'Before the fix', 'After the fix'], [
    ['Median', '8.8 s', '93 ms'],
    ['95th percentile', '16.8 s', '894 ms'],
    ['Worst', '17.4 s', '1.17 s'],
  ], [40, 30, 30], 'Relayed call on a slow, buffering link (measured on one laptop)'),
  p(`Turning the camera off now really stops it, and each person sends their camera, microphone and raised-hand state to the others, who show an avatar instead of a frozen last frame. Group calls open full screen, with raised hands moved to the front.`),

  h2('3.8 Testing'),
  p(`We wrote our own small test runner (EmberTestSuite) so the project needs no libraries. The tests start real servers on free ports and talk to them over real TLS sockets and WebSockets, the same way the apps do. All 53 pass (Table 6). The website's call-quality rules are plain JavaScript, so 11 more tests run them with Node's built-in test runner. Three extra tools help with the demo: an attack simulator that tries nine attacks against a live server, a stress harness that sends 500 messages from ten clients and checks nothing is lost or reordered, and a backup check against rootz.so.`),
  ...table(['Area', 'What the tests check', 'Tests'], tests, [22, 68, 10], 'Automated tests, all passing'),

  h2('3.9 Screenshots'),
  p(`The screenshots below are of the real website and desktop app, with the demo accounts (Alice, Bob and Charlie) that the server can create for a fresh install.`),
  ...figure('docs/screenshots/report-web-chat.png', 'A direct chat with a pinned message, reactions and the action bar of a selected message'),
  ...figure('docs/screenshots/report-web-group-poll.png', 'Group chat with a poll'),
  ...pair(['docs/screenshots/report-web-pulse.png', 'Campus Pulse feed'], ['docs/screenshots/report-web-composer.png', 'Writing a new post']),
  ...pair(['docs/screenshots/report-web-settings.png', 'Settings tab'], ['docs/screenshots/report-web-mobile.png', 'The website on a phone'], 520),
  ...figure('docs/screenshots/report-web-signup-code.png', 'Sign-up asks for the code sent by email', 330),
  ...figure('docs/screenshots/report-web-group-call.png', `Full-screen group call: Bob has raised a hand and Charlie's camera is off (the green video is Chrome's built-in test camera)`),
  ...figure('docs/screenshots/desktop-chat-amber.png', 'The Swing desktop app'),

  h2('3.10 Problems we ran into'),
  p(`Our first online demo ran through a free tunnel from a laptop, and the link changed on every restart and died whenever the laptop slept. Moving to Render fixed the link, but Render wipes its disk on restart, which is why we built the encrypted off-server copy. On rootz.so a deleted file still appeared in folder listings but returned "not found", so the restore code had to treat a listed file as possibly missing.`),
  p(`With the Nimbus look and feel, Swing ignored the usual UIManager colour keys and the theme drop-down showed dark text on a dark background; we had to set Nimbus's own palette keys and write a small renderer. A poll test failed about one time in ten because it checked a second client before the poll reached it. Adding a sleep would only have hidden the race, so the test now waits for the condition with a time limit.`),
  p(`Calling apps are restricted on many networks in the UAE, so direct WebRTC calls often failed, which is why the relay goes through the website's own HTTPS connection. Later, a security review found two holes in our own new code: a stolen session could have changed the recovery email, and a connection could keep the right to change the key backup after switching sessions. Both are fixed and have tests.`),

  h1('4 Conclusion and Future Work'),
  h2('4.1 What we achieved'),
  p(`Ember does what we set out to do. The same account can be open on a phone, a laptop and the desktop app, with live messages, ticks, statuses and notifications on all of them, and every device reads the same encrypted chats. Calls adapt to the connection and keep working where calling apps are blocked. The server recovers from crashes and restarts without losing confirmed messages, and it needs nothing beyond the JDK.`),
  p(`For us the bigger result was the learning. Interfaces stopped being an exam topic once we had to swap a TLS socket for a WebSocket without touching the rest of the client, or test the backup code against a fake store. Threads made sense once a frozen window showed us why the network code needed its own thread, and writing a log file that survives a crash taught us more about file handling than any exercise had.`),
  h2('4.2 Future work'),
  bullet('Derive the sign-in secret on the device, so the server never sees the password and cannot open the sealed key.'),
  bullet('Opus voice in the desktop app, so desktop calls use less data at the same quality.'),
  bullet('Our own TURN server, so more calls connect directly, and tests of direct calls on lossy networks.'),
  bullet('Voice notes and file attachments, and search across all chats.'),
  bullet('An SQL database through JDBC as another StorageEngine implementation, and virtual threads (Java 21) for more connections per server.'),

  h1('5 References', false),
  ...[
    'C. Horstmann, Object-Oriented Design and Patterns, 2nd ed. John Wiley and Sons, 2006.',
    'H. Schildt, Java 2: The Complete Reference, 5th ed. Tata McGraw-Hill.',
    'Oracle, Java SE 21 API Specification. https://docs.oracle.com/en/java/javase/21/docs/api/',
    'E. Rescorla, The Transport Layer Security (TLS) Protocol Version 1.3, RFC 8446, 2018.',
    'I. Fette and A. Melnikov, The WebSocket Protocol, RFC 6455, 2011.',
    'M. Thomson, Message Encryption for Web Push, RFC 8291, 2017.',
    'H. Krawczyk and P. Eronen, HKDF, RFC 5869, 2010; K. Moriarty et al., PKCS #5 v2.1 (PBKDF2), RFC 8018, 2017.',
    'J. Klensin, Simple Mail Transfer Protocol, RFC 5321, 2008.',
    'OWASP Foundation, Password Storage Cheat Sheet. https://cheatsheetseries.owasp.org/',
    'W3C, WebRTC: Real-Time Communication in Browsers (https://www.w3.org/TR/webrtc/); Mozilla, MDN Web Docs (https://developer.mozilla.org/).',
  ].map((r, i) => new Paragraph({ spacing: { after: 40, line: 252 }, indent: { left: 567, hanging: 567 }, alignment: AlignmentType.LEFT,
    children: [run('[' + (i + 1) + ']\t'), run(r)], tabStops: [{ type: TabStopType.LEFT, position: 567 }] })),
];

// ---------- page setup ----------
const footer = { default: new Footer({ children: [new Paragraph({ alignment: AlignmentType.CENTER,
  children: [new TextRun({ font: FONT, size: 20, children: [PageNumber.CURRENT] })] })] }) };
const landscape = { size: { width: PAGE_W, height: PAGE_H, orientation: PageOrientation.LANDSCAPE },
  margin: { top: L_MARGIN, bottom: L_MARGIN, left: L_MARGIN, right: L_MARGIN, header: 500, footer: 500 } };
const small = (text, o = {}) => new TextRun({ text, font: FONT, size: 20, color: '555555', ...o });
const header = (width) => ({ default: new Header({ children: [new Paragraph({ tabStops: [{ type: TabStopType.RIGHT, position: width }],
  border: { bottom: { style: BorderStyle.SINGLE, size: 4, color: RULE, space: 4 } },
  children: [small('Ember', { bold: true, color: ACCENT }), small('	CS F213 Project Report')] })] }) });
const portrait = { size: { width: PAGE_W, height: PAGE_H }, margin: { top: M_TOP, bottom: M_BOTTOM, left: M_LEFT, right: M_RIGHT, header: 640, footer: 640 } };

const sections = [{ properties: { page: portrait }, children: cover }];
let chunk = [];
let first = true;
const flush = (page) => {
  if (!chunk.length) return;
  sections.push({ properties: { page, ...(first ? { pageNumbers: { start: 1 } } : {}) }, headers: header(page === portrait ? TEXT_W : L_TEXT_W), footers: footer, children: chunk });
  chunk = []; first = false;
};
for (const item of body) {
  if (item && item.wide) { flush(portrait); chunk = item.wide; flush(PRINT ? portrait : landscape); } else chunk.push(item);
}
flush(portrait);

const doc = new Document({
  creator: 'Ember project team', title: 'Ember: Project Report', description: 'CS F213 project report',
  features: { updateFields: true },
  styles: {
    default: { document: { run: { font: FONT, size: 24 }, paragraph: { spacing: { line: 276 } } } },
    paragraphStyles: [
      { id: 'Heading1', name: 'Heading 1', basedOn: 'Normal', next: 'Normal', quickFormat: true,
        run: { font: FONT, size: 28, bold: true, color: ACCENT, allCaps: true, characterSpacing: 20 },
        paragraph: { spacing: { before: 120, after: 200 }, keepNext: true, outlineLevel: 0 } },
      { id: 'Heading2', name: 'Heading 2', basedOn: 'Normal', next: 'Normal', quickFormat: true,
        run: { font: FONT, size: 28, bold: true, color: '222222' },
        paragraph: { spacing: { before: 240, after: 100 }, keepNext: true, outlineLevel: 1 } },
    ],
  },
  numbering: { config: [{ reference: 'bullets', levels: [{ level: 0, format: LevelFormat.BULLET, text: '▪', alignment: AlignmentType.LEFT,
    style: { paragraph: { indent: { left: 540, hanging: 300 } }, run: { color: ACCENT } } }] }] },
  sections,
});
Packer.toBuffer(doc).then((buf) => { fs.writeFileSync(OUT, buf); console.log('wrote ' + OUT); });
