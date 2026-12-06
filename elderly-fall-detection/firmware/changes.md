# Firmware changes (only 3 small edits)

## 1. Include the secure client and point at your cloud server
```cpp
#include <WiFiClientSecure.h>

const char* SERVER  = "https://YOUR-APP.onrender.com";
const char* API_KEY = "3f9a1c7e5b2d4e8f9a0b1c2d3e4f5a6b";   // same value as API_KEY on the server
```

## 2. Replace sendToServer() with this version
```cpp
bool sendToServer(String path) {
  if (WiFi.status() != WL_CONNECTED) return false;

  WiFiClientSecure client;
  client.setInsecure();            // fine for a demo; use a root certificate for production

  HTTPClient http;
  http.setConnectTimeout(5000);    // cloud servers can be slow to wake up
  http.setTimeout(5000);

  String sep = (path.indexOf('?') >= 0) ? "&" : "?";
  http.begin(client, String(SERVER) + path + sep + "key=" + API_KEY);

  int response = http.GET();
  Serial.print("HTTP response: ");
  Serial.println(response);
  http.end();

  return response == 200;
}
```

## 3. Retry the fall report until it succeeds (inside networkTask)
```cpp
if (sendFallFlag) {
  if (sendToServer("/fall?g=" + String((float)fallG, 2))) {
    sendFallFlag = false;          // only clear once the server confirmed
  }
}
```
Do the same for sendCancelFlag. Otherwise a single failed request means that fall is never reported.
