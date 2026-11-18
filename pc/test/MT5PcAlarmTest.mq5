//+------------------------------------------------------------------+
//| MT5PcAlarmTest.mq5                                                 |
//| Test script for MT5 PC Alarm: shows one Alert() pop-up, then 4 s   |
//| later two at the same instant (like several indicators firing on   |
//| one candle close), so the PC bridge can be tested without waiting  |
//| for a real indicator alert. Does nothing else (no trading).        |
//| pc/test/run-test-alerts.ps1 runs it in a spare MT5 terminal.        |
//+------------------------------------------------------------------+
#property copyright "MT5 PC Alarm"
#property version   "1.10"

void OnStart()
  {
   string at = TimeToString(TimeLocal(), TIME_SECONDS);
   Alert("MT5 PC Alarm test alert 1 of 3 (on its own), shown at ", at);
   Sleep(4000);
   at = TimeToString(TimeLocal(), TIME_SECONDS);
   Alert("MT5 PC Alarm test alert 2 of 3 (same instant as 3), shown at ", at);
   Alert("MT5 PC Alarm test alert 3 of 3 (same instant as 2), shown at ", at);
  }
//+------------------------------------------------------------------+
