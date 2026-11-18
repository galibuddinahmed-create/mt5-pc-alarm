//+------------------------------------------------------------------+
//| MT5PcAlarmHiddenTest.mq5                                           |
//| Test script for MT5 PC Alarm: one Alert(), then another 30 s       |
//| later. In between, the test closes (hides) MT5's Alert window and  |
//| starts the app, to check that alerts already in a hidden Alert     |
//| window aren't counted as new ("+N more" bug, 2026-11-18).          |
//| No trading.                                                        |
//+------------------------------------------------------------------+
#property copyright "MT5 PC Alarm"
#property version   "1.00"

void OnStart()
  {
   Alert("MT5 PC Alarm hidden-window test: first alert (before the app starts), shown at ", TimeToString(TimeLocal(), TIME_SECONDS));
   Sleep(30000);
   Alert("MT5 PC Alarm hidden-window test: second alert (should be sent alone), shown at ", TimeToString(TimeLocal(), TIME_SECONDS));
  }
//+------------------------------------------------------------------+
