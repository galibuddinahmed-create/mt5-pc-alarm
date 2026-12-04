// The private link to the phone app, built into the downloadable app. The GitHub build overwrites this
// file with the LINK_TOPIC and LINK_KEY secrets (the same ones the phone app is built with) and the
// version, so the downloaded MT5-PC-Alarm-Windows.exe works on any PC without copying link.txt.
// Keep it empty in the repository: a local build reads link.txt from its folder instead.
static class BakedLink
{
    public const string Topic = "";
    public const string Key = "";
    public const string Version = "local build";
    // The Firebase sender key (base64 of the service account JSON, the FCM_SERVICE_ACCOUNT secret).
    public const string FcmKey = "";
}
