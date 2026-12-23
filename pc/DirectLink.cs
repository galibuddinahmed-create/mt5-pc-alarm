// The Wi-Fi link to the phone: the main way alerts go when the phone is on the same Wi-Fi as this PC. An
// alert then takes a fraction of a second and needs no internet. Everything is also sent by the backup
// route; the phone acts on each message once (its "mid").
//
// The phone listens; this PC finds it and connects out, so Windows Firewall needs no change:
// 1. Search: a UDP broadcast on port 47823 ("MT5PCA?1" + nonce + proof). The phone answers this PC
//    directly with its TCP port and a proof. (Windows lets an answer to a broadcast in for 3 seconds.)
// 2. Handshake over TCP: each side proves it knows the shared secret, without sending it.
// 3. Frames: 4-byte big-endian length + a sealed "m1." message. A ping every 20 seconds; the phone answers;
//    50 seconds without a word from the phone = gone, search again.
// The protocol is written out in tests/direct_reference.py. C# 5 (see build.ps1).

using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;

static class DirectLink
{
    public const int Port = 47823;
    static readonly byte[] ProbeMagic = Encoding.ASCII.GetBytes("MT5PCA?1");
    static readonly byte[] ReplyMagic = Encoding.ASCII.GetBytes("MT5PCA!1");
    const long PingEveryMs = 20000;
    const long SilentMs = 50000;
    const int ConnectTimeoutMs = 2000;
    const int HandshakeTimeoutMs = 3000;
    const int ReplyWaitMs = 1500;
    const int SearchEveryMs = 15000;

    static byte[] authKey;
    static Func<string, string> seal, open;
    static Action<string> onMessage;
    static Thread worker;
    static volatile bool stopping;
    static readonly AutoResetEvent wake = new AutoResetEvent(false);
    static readonly Stopwatch clock = Stopwatch.StartNew();
    static readonly object writeLock = new object();
    static TcpClient client;
    static NetworkStream stream;
    static long lastHeard, lastPing;
    static IPEndPoint lastPhone;
    static int justLinked;
    static int misses;

    /// <summary>For tests: connect to this address instead of searching the Wi-Fi.</summary>
    public static IPEndPoint FixedPeer;

    /// <summary>The phone's address while linked, otherwise null.</summary>
    public static string Peer { get; private set; }
    public static DateTime LinkedSince { get; private set; }
    /// <summary>Why the last attempt failed, for the window. Null while linked.</summary>
    public static string Problem { get; private set; }

    public static bool IsLinked
    {
        get
        {
            lock (writeLock) return client != null && clock.ElapsedMilliseconds - Interlocked.Read(ref lastHeard) <= SilentMs;
        }
    }

    /// <summary>True once after each new link, so the bridge can send the phone a fresh check-in over it.</summary>
    public static bool TakeJustLinked()
    {
        return Interlocked.Exchange(ref justLinked, 0) == 1;
    }

    /// <summary>received: what the phone says (opened JSON), apart from its answers to pings.</summary>
    public static void Start(byte[] key, Func<string, string> sealer, Func<string, string> opener, Action<string> received)
    {
        if (worker != null) return;
        authKey = key;
        seal = sealer;
        open = opener;
        onMessage = received;
        stopping = false;
        try
        {
            // Back on the Wi-Fi (or another network): search at once rather than at the next round.
            NetworkChange.NetworkAddressChanged += (s, e) => wake.Set();
        }
        catch (Exception)
        {
            // The regular search still finds the phone.
        }
        worker = new Thread(Run);
        worker.IsBackground = true;
        worker.Name = "wifi-link";
        worker.Start();
    }

    public static void Stop()
    {
        stopping = true;
        wake.Set();
        TcpClient c;
        lock (writeLock) c = client;
        if (c != null) Drop(c, "closing");
    }

    /// <summary>Look for the phone now (Windows woke up, for example).</summary>
    public static void SearchNow()
    {
        wake.Set();
    }

    /// <summary>Sends a sealed message to the phone. False if there's no link (it then goes by the backup only).</summary>
    public static bool Send(string sealedText)
    {
        byte[] body = Encoding.ASCII.GetBytes(sealedText);
        byte[] frame = new byte[4 + body.Length];
        frame[0] = (byte)(body.Length >> 24);
        frame[1] = (byte)(body.Length >> 16);
        frame[2] = (byte)(body.Length >> 8);
        frame[3] = (byte)body.Length;
        Buffer.BlockCopy(body, 0, frame, 4, body.Length);
        TcpClient c;
        lock (writeLock)
        {
            c = client;
            if (c == null) return false;
            try
            {
                stream.Write(frame, 0, frame.Length);
                return true;
            }
            catch (Exception)
            {
                // Dropped below, outside the lock.
            }
        }
        Drop(c, "couldn't send");
        return false;
    }

    static void Run()
    {
        while (!stopping)
        {
            try
            {
                TcpClient c;
                lock (writeLock) c = client;
                if (c == null)
                {
                    if (!Find()) wake.WaitOne(SearchEveryMs);
                    continue;
                }
                long now = clock.ElapsedMilliseconds;
                if (now - Interlocked.Read(ref lastHeard) > SilentMs)
                {
                    Drop(c, "no answer from the phone for " + (SilentMs / 1000) + " s");
                    continue;
                }
                if (now - lastPing >= PingEveryMs)
                {
                    lastPing = now;
                    Send(seal("{\"v\":1,\"type\":\"ping\",\"t\":" + UnixMs() + "}"));
                }
                wake.WaitOne(1000);
            }
            catch (Exception e)
            {
                Bridge.Log("Wi-Fi link error: " + e.Message);
                wake.WaitOne(5000);
            }
        }
    }

    /// <summary>The last address that worked first (quick), then a search of the Wi-Fi.</summary>
    static bool Find()
    {
        if (FixedPeer != null) return Connect(FixedPeer);
        if (lastPhone != null && Connect(lastPhone)) return true;
        IPEndPoint found = Search();
        if (found == null)
        {
            misses++;
            Problem = "phone not found on this PC's network";
            return false;
        }
        return Connect(found);
    }

    static IPEndPoint Search()
    {
        byte[] nonce = Random(16);
        byte[] probe = Concat(ProbeMagic, nonce, Proof("probe", nonce));
        using (var udp = new UdpClient(new IPEndPoint(IPAddress.Any, 0)))
        {
            udp.EnableBroadcast = true;
            foreach (IPAddress target in BroadcastAddresses())
            {
                try
                {
                    udp.Send(probe, probe.Length, new IPEndPoint(target, Port));
                }
                catch (SocketException)
                {
                    // That network can't broadcast; try the others.
                }
            }
            var waited = Stopwatch.StartNew();
            while (waited.ElapsedMilliseconds < ReplyWaitMs)
            {
                udp.Client.ReceiveTimeout = Math.Max(1, ReplyWaitMs - (int)waited.ElapsedMilliseconds);
                IPEndPoint from = null;
                byte[] data;
                try
                {
                    data = udp.Receive(ref from);
                }
                catch (SocketException)
                {
                    break; // nobody answered in time
                }
                int port = ParseReply(data, nonce);
                if (port > 0) return new IPEndPoint(from.Address, port);
            }
        }
        return null;
    }

    /// <summary>The phone's TCP port from a genuine answer to this search, otherwise 0.</summary>
    static int ParseReply(byte[] data, byte[] nonce)
    {
        if (data == null || data.Length != 58 || !StartsWith(data, ReplyMagic, 0) || !StartsWith(data, nonce, 8)) return 0;
        byte[] port = new[] { data[24], data[25] };
        byte[] proof = new byte[32];
        Buffer.BlockCopy(data, 26, proof, 0, 32);
        if (!SameBytes(proof, Proof("reply", nonce, port))) return 0;
        return (port[0] << 8) | port[1];
    }

    /// <summary>255.255.255.255 and each network's own broadcast address (e.g. 192.168.1.255).</summary>
    static List<IPAddress> BroadcastAddresses()
    {
        var list = new List<IPAddress> { IPAddress.Broadcast };
        try
        {
            foreach (NetworkInterface ni in NetworkInterface.GetAllNetworkInterfaces())
            {
                if (ni.OperationalStatus != OperationalStatus.Up || ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                foreach (UnicastIPAddressInformation ua in ni.GetIPProperties().UnicastAddresses)
                {
                    if (ua.Address.AddressFamily != AddressFamily.InterNetwork || ua.IPv4Mask == null) continue;
                    byte[] ip = ua.Address.GetAddressBytes();
                    byte[] mask = ua.IPv4Mask.GetAddressBytes();
                    if (mask.Length != 4 || (mask[0] | mask[1] | mask[2] | mask[3]) == 0) continue;
                    var b = new byte[4];
                    for (int i = 0; i < 4; i++) b[i] = (byte)(ip[i] | ~mask[i]);
                    var address = new IPAddress(b);
                    if (!list.Contains(address)) list.Add(address);
                }
            }
        }
        catch (Exception)
        {
            // 255.255.255.255 alone usually works.
        }
        return list;
    }

    static bool Connect(IPEndPoint phone)
    {
        var c = new TcpClient(AddressFamily.InterNetwork);
        try
        {
            IAsyncResult attempt = c.BeginConnect(phone.Address, phone.Port, null, null);
            bool connected;
            using (WaitHandle wait = attempt.AsyncWaitHandle)
            {
                connected = wait.WaitOne(ConnectTimeoutMs);
            }
            if (!connected)
            {
                c.Close();
                return false;
            }
            c.EndConnect(attempt);
            c.NoDelay = true;
            NetworkStream s = c.GetStream();
            s.ReadTimeout = HandshakeTimeoutMs;
            s.WriteTimeout = HandshakeTimeoutMs;
            byte[] np = ReadExact(s, 16);
            byte[] nc = Random(16);
            byte[] hello = Concat(nc, Proof("pc", np, nc));
            s.Write(hello, 0, hello.Length);
            byte[] answer = ReadExact(s, 32);
            if (!SameBytes(answer, Proof("phone", nc, np)))
            {
                c.Close();
                Problem = "something at " + phone + " answered, but not with this link's key";
                return false;
            }
            // Silence is judged by the clock (pings), so reads may block; a stuck write still gives up.
            s.ReadTimeout = Timeout.Infinite;
            s.WriteTimeout = 5000;
            long now = clock.ElapsedMilliseconds;
            Interlocked.Exchange(ref lastHeard, now);
            lastPing = now;
            lock (writeLock)
            {
                client = c;
                stream = s;
                Peer = phone.Address.ToString();
                LinkedSince = DateTime.UtcNow;
            }
            lastPhone = phone;
            Problem = null;
            misses = 0;
            Interlocked.Exchange(ref justLinked, 1);
            Bridge.Log("Wi-Fi link to the phone is up (" + phone + ").");
            var reader = new Thread(() => ReadLoop(c, s));
            reader.IsBackground = true;
            reader.Name = "wifi-read";
            reader.Start();
            return true;
        }
        catch (Exception)
        {
            c.Close();
            return false;
        }
    }

    /// <summary>Anything from the phone (its answers to pings, its hello) shows it's still there.</summary>
    static void ReadLoop(TcpClient c, NetworkStream s)
    {
        string why = "the phone closed it";
        try
        {
            while (!stopping)
            {
                byte[] head = ReadExact(s, 4);
                int length = (head[0] << 24) | (head[1] << 16) | (head[2] << 8) | head[3];
                if (length < 1 || length > 65536)
                {
                    why = "garbled data";
                    break;
                }
                byte[] frame = ReadExact(s, length);
                Interlocked.Exchange(ref lastHeard, clock.ElapsedMilliseconds);
                string json = open(Encoding.ASCII.GetString(frame));
                if (json != null && !Regex.IsMatch(json, @"""type""\s*:\s*""pong""") && onMessage != null)
                {
                    try
                    {
                        onMessage(json);
                    }
                    catch (Exception e)
                    {
                        Bridge.Log("Couldn't handle the phone's message: " + e.Message);
                    }
                }
            }
        }
        catch (Exception)
        {
            // Closed or reset.
        }
        Drop(c, why);
    }

    static void Drop(TcpClient c, string why)
    {
        lock (writeLock)
        {
            if (client != c) return;
            client = null;
            stream = null;
        }
        Peer = null;
        try
        {
            c.Close();
        }
        catch (Exception)
        {
            // Gone anyway.
        }
        Bridge.Log("Wi-Fi link to the phone is down (" + why + ").");
        wake.Set();
    }

    // ---- Proofs ---------------------------------------------------------------------------------

    /// <summary>HMAC-SHA256(authKey, label + parts): shows this end knows the secret without revealing it.</summary>
    public static byte[] Proof(string label, params byte[][] parts)
    {
        return ProofWith(authKey, label, parts);
    }

    public static byte[] ProofWith(byte[] key, string label, params byte[][] parts)
    {
        var data = new List<byte>(Encoding.ASCII.GetBytes(label));
        foreach (byte[] p in parts) data.AddRange(p);
        using (var h = new HMACSHA256(key)) return h.ComputeHash(data.ToArray());
    }

    static byte[] ReadExact(NetworkStream s, int n)
    {
        var data = new byte[n];
        int got = 0;
        while (got < n)
        {
            int read = s.Read(data, got, n - got);
            if (read <= 0) throw new SocketException((int)SocketError.ConnectionReset);
            got += read;
        }
        return data;
    }

    static byte[] Random(int n)
    {
        var b = new byte[n];
        using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(b);
        return b;
    }

    static byte[] Concat(params byte[][] parts)
    {
        var all = new List<byte>();
        foreach (byte[] p in parts) all.AddRange(p);
        return all.ToArray();
    }

    static bool StartsWith(byte[] data, byte[] prefix, int at)
    {
        if (data.Length < at + prefix.Length) return false;
        for (int i = 0; i < prefix.Length; i++) if (data[at + i] != prefix[i]) return false;
        return true;
    }

    static bool SameBytes(byte[] a, byte[] b)
    {
        if (a == null || b == null || a.Length != b.Length) return false;
        int diff = 0;
        for (int i = 0; i < a.Length; i++) diff |= a[i] ^ b[i];
        return diff == 0;
    }

    static long UnixMs()
    {
        return (long)(DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds;
    }
}
