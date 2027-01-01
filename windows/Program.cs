using System.Text.Json;
using LibVLCSharp.Shared;
using LibVLCSharp.WinForms;

static class Program {
  [STAThread]
  static void Main(string[] args) {
    ApplicationConfiguration.Initialize();
    Core.Initialize();
    Application.Run(new Player(args.Length > 0 ? args[0] : null));
  }
}

class Player : Form {
  static readonly Color Back = Color.FromArgb(17, 21, 28), Accent = Color.FromArgb(61, 155, 255);
  readonly LibVLC vlc = new LibVLC();
  readonly MediaPlayer mp;
  readonly VideoView view = new VideoView { Dock = DockStyle.Fill, BackColor = Color.Black };
  readonly TrackBar seek = new TrackBar { Dock = DockStyle.Top, Maximum = 1000, TickStyle = TickStyle.None, Height = 30 };
  readonly FlowLayoutPanel bar = new FlowLayoutPanel { Dock = DockStyle.Fill, RightToLeft = RightToLeft.Yes, WrapContents = false };
  readonly Panel bottom = new Panel { Dock = DockStyle.Bottom, Height = 80, BackColor = Back };
  readonly Label time = new Label { AutoSize = true, ForeColor = Color.White, Margin = new Padding(12, 14, 12, 0), RightToLeft = RightToLeft.No };
  readonly Button playButton;
  readonly System.Windows.Forms.Timer tick = new System.Windows.Forms.Timer { Interval = 300 };
  readonly string store = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "XylenPlayer", "positions.json");
  Dictionary<string, long> positions = new();
  string current; bool dragging, full; long resume; int volume = 12, ticks;
  Media media;

  public Player(string first) {
    Text = "Xylen Player"; BackColor = Back; Size = new Size(1100, 700); KeyPreview = true; AllowDrop = true;
    StartPosition = FormStartPosition.CenterScreen; Font = new Font("Segoe UI", 10);
    mp = new MediaPlayer(vlc) { EnableKeyInput = false, EnableMouseInput = false };
    view.MediaPlayer = mp;
    try { positions = JsonSerializer.Deserialize<Dictionary<string, long>>(File.ReadAllText(store)) ?? new(); } catch { }

    Add("باز کردن فایل", OpenFile);
    Add("پخش لینک", OpenLink);
    playButton = Add("پخش", Toggle);
    Add("صدای فیلم", b => Tracks(b, true));
    Add("زیرنویس", b => Tracks(b, false));
    Add("سرعت", Speed);
    Add("تمام‌صفحه", Full);
    bar.Controls.Add(time);
    bottom.Controls.Add(bar); bottom.Controls.Add(seek);
    Controls.Add(view); Controls.Add(bottom);

    seek.MouseDown += (s, e) => { dragging = true; seek.Value = Math.Clamp(e.X * 1000 / Math.Max(1, seek.Width), 0, 1000); };
    seek.MouseUp += (s, e) => { if (mp.Length > 0) mp.Time = mp.Length * seek.Value / 1000; dragging = false; };
    view.DoubleClick += (s, e) => Full();
    DragEnter += (s, e) => { if (e.Data.GetDataPresent(DataFormats.FileDrop)) e.Effect = DragDropEffects.Copy; };
    DragDrop += (s, e) => Play(((string[])e.Data.GetData(DataFormats.FileDrop))[0]);
    tick.Tick += (s, e) => Update_(); tick.Start();
    FormClosing += (s, e) => { Remember(); tick.Stop(); mp.Stop(); };
    Shown += (s, e) => { if (first != null) Play(first); };
  }

  Button Add(string text, Action run) => Add(text, _ => run());
  Button Add(string text, Action<Button> run) {
    var b = new Button { Text = text, AutoSize = true, FlatStyle = FlatStyle.Flat, ForeColor = Color.White, BackColor = Color.FromArgb(32, 42, 56), Margin = new Padding(4, 6, 4, 6), Padding = new Padding(8, 2, 8, 2), TabStop = false };
    b.FlatAppearance.BorderColor = Accent;
    b.Click += (s, e) => run(b);
    bar.Controls.Add(b);
    return b;
  }

  void OpenFile() {
    using var d = new OpenFileDialog { Filter = "Video|*.mp4;*.mkv;*.avi;*.mov;*.webm;*.ts;*.m4v;*.flv;*.wmv|All files|*.*" };
    if (d.ShowDialog(this) == DialogResult.OK) Play(d.FileName);
  }

  void OpenLink() {
    using var f = new Form { Text = "پخش لینک", Size = new Size(520, 130), StartPosition = FormStartPosition.CenterParent, FormBorderStyle = FormBorderStyle.FixedDialog, MaximizeBox = false, MinimizeBox = false };
    var box = new TextBox { Dock = DockStyle.Top };
    var ok = new Button { Text = "پخش", Dock = DockStyle.Bottom, Height = 32, DialogResult = DialogResult.OK };
    f.Controls.Add(box); f.Controls.Add(ok); f.AcceptButton = ok;
    if (f.ShowDialog(this) == DialogResult.OK && Uri.TryCreate(box.Text.Trim(), UriKind.Absolute, out var u) && u.Scheme is "http" or "https" or "rtsp" or "rtmp") Play(box.Text.Trim());
  }

  void Play(string source) {
    Remember();
    current = source;
    resume = positions.GetValueOrDefault(source);
    var old = media;
    media = File.Exists(source) ? new Media(vlc, source, FromType.FromPath) : new Media(vlc, new Uri(source));
    mp.Play(media); old?.Dispose();
    mp.Volume = volume * 100 / 15;
    Text = "Xylen Player - " + Path.GetFileName(source);
  }

  void Remember() {
    if (current == null || mp.Length <= 0) return;
    if (mp.Time > 5000 && mp.Time < mp.Length - 10000) positions[current] = mp.Time; else positions.Remove(current);
    try { Directory.CreateDirectory(Path.GetDirectoryName(store)); File.WriteAllText(store, JsonSerializer.Serialize(positions)); } catch { }
  }

  void Toggle() { if (current == null) OpenFile(); else if (mp.State == VLCState.Ended) Play(current); else mp.Pause(); }

  void Tracks(Button b, bool audio) {
    var menu = new ContextMenuStrip { RightToLeft = RightToLeft.Yes };
    foreach (var t in audio ? mp.AudioTrackDescription : mp.SpuDescription) {
      var id = t.Id;
      var item = new ToolStripMenuItem(t.Name) { Checked = id == (audio ? mp.AudioTrack : mp.Spu) };
      item.Click += (s, e) => { if (audio) mp.SetAudioTrack(id); else mp.SetSpu(id); };
      menu.Items.Add(item);
    }
    if (!audio) menu.Items.Add("افزودن فایل زیرنویس…", null, (s, e) => {
      using var d = new OpenFileDialog { Filter = "Subtitle|*.srt;*.ass;*.ssa;*.vtt;*.sub" };
      if (current != null && d.ShowDialog(this) == DialogResult.OK) mp.AddSlave(MediaSlaveType.Subtitle, new Uri(d.FileName).AbsoluteUri, true);
    });
    menu.Show(b, new Point(0, -menu.PreferredSize.Height));
  }

  void Speed(Button b) {
    var menu = new ContextMenuStrip();
    foreach (var r in new[] { 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f }) menu.Items.Add(r + "x", null, (s, e) => mp.SetRate(r));
    menu.Show(b, new Point(0, -menu.PreferredSize.Height));
  }

  void Full() {
    full = !full;
    if (full) { WindowState = FormWindowState.Normal; FormBorderStyle = FormBorderStyle.None; WindowState = FormWindowState.Maximized; bottom.Visible = false; }
    else { FormBorderStyle = FormBorderStyle.Sizable; WindowState = FormWindowState.Normal; bottom.Visible = true; }
  }

  void Volume_(int by) {
    volume = Math.Clamp(volume + by, 0, 30);
    mp.Volume = volume * 100 / 15;
    Text = $"Xylen Player - صدا {volume} / 15";
  }

  void Jump(int seconds) { if (mp.Length > 0) mp.Time = Math.Clamp(mp.Time + seconds * 1000, 0, mp.Length - 1000); }

  protected override bool ProcessCmdKey(ref Message msg, Keys key) {
    switch (key) {
      case Keys.Space: Toggle(); return true;
      case Keys.Left: Jump(-10); return true;
      case Keys.Right: Jump(10); return true;
      case Keys.Up: Volume_(1); return true;
      case Keys.Down: Volume_(-1); return true;
      case Keys.F or Keys.F11: Full(); return true;
      case Keys.Escape when full: Full(); return true;
      case Keys.Control | Keys.O: OpenFile(); return true;
    }
    return base.ProcessCmdKey(ref msg, key);
  }

  static string Clock(long ms) => TimeSpan.FromMilliseconds(Math.Max(0, ms)).ToString(@"h\:mm\:ss");

  void Update_() {
    if (resume > 0 && mp.IsPlaying && mp.Length > resume) { mp.Time = resume; resume = 0; }
    if (!dragging && mp.Length > 0) seek.Value = (int)Math.Clamp(mp.Time * 1000 / mp.Length, 0, 1000);
    time.Text = Clock(mp.Time) + " / " + Clock(mp.Length);
    playButton.Text = mp.IsPlaying ? "توقف" : "پخش";
    if (mp.IsPlaying && ++ticks % 30 == 0) Remember();
  }
}
