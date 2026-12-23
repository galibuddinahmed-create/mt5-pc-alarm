// The backup route: Firebase Cloud Messaging (FCM), Google's push service. Used for every message the Wi-Fi
// link may not have delivered (the phone acts on each "mid" once). High-priority FCM messages wake the phone
// through Google Play services even in battery saver, and work from anywhere with internet.
//
// Sends with the FCM HTTP v1 API as a service account of the owner's Firebase project "mt5-pc-alarm" that
// may only send messages ("Firebase Cloud Messaging API Admin"). Its key is built into the downloaded app
// (BakedLink.FcmKey, from the FCM_SERVICE_ACCOUNT secret); a local build reads fcm.json from its folder.
// The messages stay sealed with the link key, so the key can't be used to fake an alert.
//
// The phone tells this PC its own FCM address (token) over the Wi-Fi link; until then, and if that address
// stops working, messages go to the phone's topic, a name derived from the link secret.
// C# 5 (see build.ps1).

using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;

static class Fcm
{
    const string TokenUrl = "https://oauth2.googleapis.com/token";
    const string Scope = "https://www.googleapis.com/auth/firebase.messaging";

    static readonly object sync = new object();
    static string projectId, clientEmail, keyId;
    static RSA signer;
    static string topic;
    static string deviceToken;
    static string tokenFile;
    static string accessToken;
    static DateTime accessTokenUntil;

    /// <summary>"built in", "fcm.json" or null (no backup by Firebase).</summary>
    public static string Source { get; private set; }

    public static bool Configured
    {
        get { return signer != null && topic != null; }
    }

    /// <summary>True when messages go to the phone's own address (learnt over the Wi-Fi), not only its topic.</summary>
    public static bool KnowsPhone
    {
        get { lock (sync) return deviceToken != null; }
    }

    /// <summary>serviceAccountJson: the key file's text. Returns false (and logs why) if it can't be used.</summary>
    public static bool Init(string serviceAccountJson, string source, string phoneTopic, string folder)
    {
        try
        {
            var o = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(serviceAccountJson);
            projectId = (string)o["project_id"];
            clientEmail = (string)o["client_email"];
            keyId = o.ContainsKey("private_key_id") ? (string)o["private_key_id"] : null;
            string pem = (string)o["private_key"];
            string body = pem.Replace("-----BEGIN PRIVATE KEY-----", "").Replace("-----END PRIVATE KEY-----", "")
                .Replace("\r", "").Replace("\n", "").Trim();
            CngKey key = CngKey.Import(Convert.FromBase64String(body), CngKeyBlobFormat.Pkcs8PrivateBlob);
            signer = new RSACng(key);
            topic = phoneTopic;
            Source = source;
            tokenFile = Path.Combine(folder, "push.txt");
            try
            {
                if (File.Exists(tokenFile))
                {
                    string saved = File.ReadAllText(tokenFile).Trim();
                    if (saved.Length > 0) deviceToken = saved;
                }
            }
            catch (Exception)
            {
                // Messages go to the topic until the phone says its address again.
            }
            return true;
        }
        catch (Exception e)
        {
            signer = null;
            Bridge.Log("The Firebase key can't be used (" + e.GetType().Name + ": " + e.Message + "); no backup by Firebase.");
            return false;
        }
    }

    /// <summary>The phone's own FCM address, sent by the phone over the Wi-Fi link.</summary>
    public static void SetDeviceToken(string token)
    {
        if (string.IsNullOrEmpty(token)) return;
        lock (sync)
        {
            if (token == deviceToken) return;
            deviceToken = token;
        }
        try
        {
            File.WriteAllText(tokenFile, token);
        }
        catch (Exception)
        {
            // Kept in memory; the phone says it again at the next link.
        }
        Bridge.Log("Firebase: the phone's own address arrived over the Wi-Fi; messages go straight to it.");
    }

    /// <summary>
    /// Sends one sealed message. urgent = wakes the phone at once (alerts); otherwise Android may hold it
    /// until the phone next wakes (check-ins). validateOnly = Firebase checks it and sends nothing.
    /// </summary>
    public static bool Send(string sealedText, bool urgent, int timeoutMs, bool validateOnly, out string error, out int status)
    {
        error = null;
        status = 0;
        if (!Configured)
        {
            error = "not set up";
            return false;
        }
        string device;
        lock (sync) device = deviceToken;
        for (int attempt = 0; attempt < 3; attempt++)
        {
            string target = device != null ? "\"token\":" + Json(device) : "\"topic\":" + Json(topic);
            // direct_boot_ok: without it Google holds the message while the phone has restarted but nobody
            // has typed the PIN yet, and the alarm wouldn't ring until the first unlock.
            string body = "{" + (validateOnly ? "\"validate_only\":true," : "") + "\"message\":{" + target +
                ",\"data\":{\"m\":" + Json(sealedText) + "}" +
                ",\"android\":{\"priority\":\"" + (urgent ? "HIGH" : "NORMAL") +
                "\",\"ttl\":\"43200s\",\"direct_boot_ok\":true}}}";
            string bearer = AccessToken(timeoutMs, out error);
            if (bearer == null) return false;
            string answer;
            if (Post("https://fcm.googleapis.com/v1/projects/" + projectId + "/messages:send", "application/json", body,
                "Bearer " + bearer, timeoutMs, out answer, out status, out error))
            {
                return true;
            }
            if (status == 401)
            {
                lock (sync) accessToken = null; // expired early: sign in again
                continue;
            }
            if (device != null && (status == 404 || status == 400) && (answer ?? "").Contains("UNREGISTERED") ||
                device != null && status == 400 && (answer ?? "").Contains("registration token"))
            {
                // The app was reinstalled (new address): use the topic until the phone says its new one.
                lock (sync) if (deviceToken == device) deviceToken = null;
                try
                {
                    File.Delete(tokenFile);
                }
                catch (Exception)
                {
                }
                Bridge.Log("Firebase: the phone's saved address stopped working; using its topic.");
                device = null;
                continue;
            }
            if (answer != null) error += ": " + Shorten(answer, 160);
            return false;
        }
        return false;
    }

    /// <summary>An OAuth access token for the service account, signed in again when it's close to expiring.</summary>
    static string AccessToken(int timeoutMs, out string error)
    {
        error = null;
        lock (sync)
        {
            if (accessToken != null && DateTime.UtcNow < accessTokenUntil) return accessToken;
        }
        long now = (long)(DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalSeconds;
        string header = "{\"alg\":\"RS256\",\"typ\":\"JWT\"" + (keyId != null ? ",\"kid\":" + Json(keyId) : "") + "}";
        string claims = "{\"iss\":" + Json(clientEmail) + ",\"scope\":" + Json(Scope) + ",\"aud\":" + Json(TokenUrl) +
            ",\"iat\":" + now + ",\"exp\":" + (now + 3600) + "}";
        string signing = B64Url(Encoding.UTF8.GetBytes(header)) + "." + B64Url(Encoding.UTF8.GetBytes(claims));
        byte[] signature;
        lock (sync) signature = signer.SignData(Encoding.ASCII.GetBytes(signing), HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        string form = "grant_type=" + Uri.EscapeDataString("urn:ietf:params:oauth:grant-type:jwt-bearer") +
            "&assertion=" + signing + "." + B64Url(signature);
        string answer;
        int status;
        if (!Post(TokenUrl, "application/x-www-form-urlencoded", form, null, timeoutMs, out answer, out status, out error))
        {
            error = "Google sign-in: " + error;
            return null;
        }
        try
        {
            var o = new JavaScriptSerializer().Deserialize<Dictionary<string, object>>(answer);
            string token = (string)o["access_token"];
            int seconds = Convert.ToInt32(o["expires_in"]);
            lock (sync)
            {
                accessToken = token;
                accessTokenUntil = DateTime.UtcNow.AddSeconds(Math.Max(60, seconds - 300));
            }
            return token;
        }
        catch (Exception e)
        {
            error = "Google sign-in answer: " + e.GetType().Name;
            return null;
        }
    }

    static bool Post(string url, string contentType, string body, string authorization, int timeoutMs,
        out string answer, out int status, out string error)
    {
        answer = null;
        status = 0;
        error = null;
        try
        {
            var request = (HttpWebRequest)WebRequest.Create(url);
            request.Method = "POST";
            request.Timeout = timeoutMs;
            request.ReadWriteTimeout = timeoutMs;
            request.ContentType = contentType;
            request.UserAgent = "MT5PcAlarm/" + Bridge.AppVersion;
            if (authorization != null) request.Headers["Authorization"] = authorization;
            byte[] data = Encoding.UTF8.GetBytes(body);
            request.ContentLength = data.Length;
            using (Stream s = request.GetRequestStream()) s.Write(data, 0, data.Length);
            using (var response = (HttpWebResponse)request.GetResponse())
            {
                status = (int)response.StatusCode;
                using (var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8)) answer = reader.ReadToEnd();
            }
            return true;
        }
        catch (WebException e)
        {
            var response = e.Response as HttpWebResponse;
            if (response != null)
            {
                using (response)
                {
                    status = (int)response.StatusCode;
                    error = "HTTP " + status;
                    try
                    {
                        using (var reader = new StreamReader(response.GetResponseStream(), Encoding.UTF8)) answer = reader.ReadToEnd();
                    }
                    catch (Exception)
                    {
                    }
                }
            }
            else
            {
                error = e.Status.ToString();
            }
            return false;
        }
        catch (Exception e)
        {
            error = e.GetType().Name + ": " + e.Message;
            return false;
        }
    }

    static string B64Url(byte[] data)
    {
        return Convert.ToBase64String(data).TrimEnd('=').Replace('+', '-').Replace('/', '_');
    }

    static string Json(string s)
    {
        var b = new StringBuilder("\"");
        foreach (char c in s ?? "")
        {
            if (c == '"' || c == '\\') b.Append('\\').Append(c);
            else if (c < 0x20) b.Append("\\u").Append(((int)c).ToString("x4"));
            else b.Append(c);
        }
        return b.Append('"').ToString();
    }

    static string Shorten(string s, int max)
    {
        s = s.Replace("\r", " ").Replace("\n", " ");
        return s.Length <= max ? s : s.Substring(0, max) + "…";
    }
}
