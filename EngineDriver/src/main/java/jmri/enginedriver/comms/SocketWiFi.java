/* Copyright (C) 2017-2026 M. Steve Todd mstevetodd@gmail.com

This program is free software; you can redistribute it and/or modify
it under the terms of the GNU General Public License as published by
the Free Software Foundation; either version 3 of the License, or
(at your option) any later version.

This program is distributed in the hope that it will be useful,
but WITHOUT ANY WARRANTY; without even the implied warranty of
MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
GNU General Public License for more details.

You should have received a copy of the GNU General Public License
along with this program; if not, write to the Free Software
Foundation, Inc., 59 Temple Place, Suite 330, Boston, MA  02111-1307  USA
 */

package jmri.enginedriver.comms;

import static android.widget.Toast.LENGTH_SHORT;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.widget.Toast;


import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

import jmri.enginedriver.R;
import jmri.enginedriver.threaded_application;
import jmri.enginedriver.type.activity_id_type;
import jmri.enginedriver.type.alert_bundle_tag_type;
import jmri.enginedriver.type.connection_type;
import jmri.enginedriver.type.message_type;
import jmri.enginedriver.util.LocalNetwork;

class SocketWiFi {
    public static final String activityName = "SocketWiFi";
    InetAddress host_address;
    private volatile Socket clientSocket = null;
    private volatile BufferedReader inputBR = null;
    static final int BUFFER_SIZE = 8192;
    private volatile PrintWriter outputPW = null;
    private Thread readerThread = null;                 // reads and processes the inbound messages; a new one for each start
    private volatile boolean endRead = false;           //signals rcvr to terminate
    private volatile boolean socketGood = false;        //indicates socket condition
    private volatile boolean inboundTimeout = false;    //indicates inbound messages are not arriving from WiT
    private boolean firstConnect = false;               //indicates initial socket connection was achieved
    private int connectTimeoutMs = 3000; //connection timeout in milliseconds
    private int socketTimeoutMs = 500; //socket timeout in milliseconds
    private static final int READER_EXIT_ALLOWANCE_MS = 500;   // extra time allowed for the reader thread to finish on shutdown
    private static final long RECONNECT_RETRY_INTERVAL_MS = 500L;  // time between attempts to re-establish a lost connection
    private volatile boolean reconnectAllowed = true;   // false once the connection is being closed on purpose
    private final Runnable reconnectRetry = this::retryReconnect;  // re-establishes a lost connection, on the comm thread

    /** @noinspection FieldCanBeLocal*/
    private final int MAX_INBOUND_TIMEOUT_RETRIES = 2;
    private int inboundTimeoutRetryCount = 0;           // number of consecutive inbound timeouts
    boolean inboundTimeoutRecovery = false;     // attempting to force WiT to respond


    static SharedPreferences prefs;
    static threaded_application mainapp;
    static comm_thread commThread;

    SocketWiFi(threaded_application mainapp, SharedPreferences prefs, comm_thread commThread) {
        SocketWiFi.prefs = prefs;
        SocketWiFi.mainapp = mainapp;
        SocketWiFi.commThread = commThread;
    }

    public boolean connect() {

        //use local socketOk instead of setting socketGood so that the rcvr doesn't resume until connect() is done
        //select the network before the socket is opened, so that the first attempt already goes over Wi-Fi
        mainapp.prefAllowMobileData = prefs.getBoolean("prefAllowMobileData", false);
        boolean socketOk = LocalNetwork.select(mainapp, mainapp.prefAllowMobileData);

        connectTimeoutMs = Integer.parseInt(prefs.getString("prefConnectTimeoutMs", mainapp.getResources().getString(R.string.prefConnectTimeoutMsDefaultValue)));
        socketTimeoutMs = Integer.parseInt(prefs.getString("prefSocketTimeoutMs", mainapp.getResources().getString(R.string.prefSocketTimeoutMsDefaultValue)));

        mainapp.connectionType = connection_type.TCP;

        //validate address
        if (socketOk) {
            try {
                host_address = InetAddress.getByName(mainapp.host_ip);
            } catch (UnknownHostException except) {
                mainapp.safeToast(mainapp.getApplicationContext().getResources().getString(R.string.toastThreadedAppCantDetermineIp, mainapp.host_ip), LENGTH_SHORT);
                socketOk = false;
            } catch (Exception except) {
                threaded_application.logging('e',activityName + ": connect(): Unknown error.", except);
                socketOk = false;
            }
        }

        //socket
        if (socketOk) {
            try {
                //look for someone to answer on specified socket, and set timeout
                threaded_application.logging(activityName + ": SocketWiFi: Opening socket, connectTimeout=" + connectTimeoutMs + " and socketTimeout=" + socketTimeoutMs);
                threaded_application.logging(activityName + ": SocketWiFi: Opening socket, ip=" + mainapp.host_ip + "port=" + mainapp.port);
                clientSocket = new Socket();
                InetSocketAddress sa = new InetSocketAddress(mainapp.host_ip, mainapp.port);
                clientSocket.connect(sa, connectTimeoutMs);
                threaded_application.logging(activityName + ": SocketWiFi: Opening socket: Connect successful.");
                clientSocket.setSoTimeout(socketTimeoutMs);
                threaded_application.logging(activityName + ": SocketWiFi: Opening socket: set timeout successful.");
            } catch (Exception except) {
                if (!firstConnect) {
//                        mainapp.safeToast(mainapp.getApplicationContext().getResources().getString(R.string.toastThreadedAppCantConnect,
//                                mainapp.host_ip, Integer.toString(mainapp.port), mainapp.client_address, except.getMessage()), Toast.LENGTH_LONG);

                    Bundle bundle = new Bundle();
                    String message = mainapp.getApplicationContext().getResources().getString(R.string.toastThreadedAppCantConnect,
                            mainapp.host_ip,
                            Integer.toString(mainapp.port),
                            mainapp.client_address,
                            except.getMessage());
                    bundle.putString(alert_bundle_tag_type.RESPONSE, message);
                    mainapp.alertActivitiesWithBundle(message_type.CONNECTION_FAILED, bundle, activity_id_type.CONNECTION);

                }
                if ((!mainapp.client_type.equals("WIFI")) && (mainapp.prefAllowMobileData)) { //show additional message if using mobile data
                    threaded_application.logging(activityName + ": SocketWiFi: Opening socket: Using mobile network, not WIFI. Check your WiFi settings and Preferences.");
                    mainapp.safeToast(mainapp.getApplicationContext().getResources().getString(R.string.toastThreadedAppNotWIFI,
                            mainapp.client_type), Toast.LENGTH_LONG);
                }
                socketOk = false;
            }
        }

        //rcvr
        if (socketOk) {
            try {
                inputBR = new BufferedReader(new InputStreamReader(clientSocket.getInputStream()), BUFFER_SIZE);
            } catch (IOException except) {
                mainapp.safeToast(mainapp.getApplicationContext().getResources().getString(R.string.toastThreadedAppErrorInputStream, except.getMessage()), LENGTH_SHORT);
                socketOk = false;
            }
        }

        //start the reader thread, unless one is still running from before a reconnection.
        //A Thread cannot be restarted once it has ended, so a new one is created each time.
        if (socketOk) {
            if ((readerThread == null) || (!readerThread.isAlive())) {
                endRead = false;
                readerThread = new Thread(this::readLoop, "socketWiFi");
                readerThread.start();
            }
        }

        //xmtr
        if (socketOk) {
            try {
                outputPW = new PrintWriter(new OutputStreamWriter(clientSocket.getOutputStream()), true);
                if (outputPW.checkError()) {
                    socketOk = false;
                }
            } catch (IOException e) {
                mainapp.safeToast(mainapp.getApplicationContext().getResources().getString(R.string.toastThreadedAppErrorCreatingOutputStream, e.getMessage()), LENGTH_SHORT);
                socketOk = false;
            }
        }
        socketGood = socketOk;
        if (socketOk)
            firstConnect = true;
        return socketOk;
    }

    public void disconnect(boolean shutdown) {
        disconnect(shutdown, false);
    }

    public void disconnect(boolean shutdown, boolean fastShutdown) {
        threaded_application.logging(activityName + ": SocketWiFi: disconnect()");
        if (shutdown) {
            endRead = true;
            cancelReconnect();
        }

        socketGood = false;

        //close socket; this also ends any blocked read in the reader thread at once
        Socket socket = clientSocket;
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception e) {
                threaded_application.logging(activityName + ": SocketWiFi(): Error closing the Socket: " + e.getMessage());
            }
        }

        // on a full shutdown, give the reader thread a short time to finish
        Thread reader = readerThread;
        if (shutdown && !fastShutdown && (reader != null) && (reader != Thread.currentThread())) {
            try {
                reader.join(socketTimeoutMs + READER_EXIT_ALLOWANCE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (reader.isAlive()) {
                threaded_application.logging(activityName + ": SocketWiFi: disconnect(): reader thread still running");
            }
        }
    }

    //read the input buffer
    private void readLoop() {
        String str;
        StringBuilder multiLineStr = new StringBuilder();
        String tempStr = "";
        //continue reading until signaled to exit by endRead
        while (!endRead) {
            if (socketGood) {        //skip read when the socket is down
                BufferedReader reader = inputBR;    // the connection read from; a reconnection replaces it
                try {
                    if ((str = reader.readLine()) != null) {
                        if (!str.isEmpty()) {
                            threaded_application.extendedLogging(activityName + ": <<-- " + str);
                            comm_thread.heart.restartInboundInterval();
                            clearInboundTimeout();
                            if (mainapp.isWiThrottleProtocol()) {
                                processResponse(str);
                            } else {
                                if (str.contains(">")) {
                                    if (multiLineStr.length() > 0) {
                                        multiLineStr.append(str);
                                        tempStr = multiLineStr.toString();
                                        multiLineStr = new StringBuilder();
                                    } else {
                                        tempStr = str;
                                    }
                                    tempStr = replaceAnglesInQuotes(tempStr);

                                    String[] cmds = tempStr.split("><");
                                    if (cmds.length == 1) { // multiple concatenated commands
                                        processResponse(tempStr);
                                    } else {
                                        for (String cmd : cmds) {
                                            if (cmd.isEmpty()) continue;
                                            String fullCmd = cmd;
                                            if (fullCmd.charAt(0) != '<') fullCmd = "<" + fullCmd;
                                            if (fullCmd.charAt(fullCmd.length() - 1) != '>') fullCmd = fullCmd + ">";
                                            processResponse(fullCmd);
                                        }
                                    }
                                } else { // multi-line response
                                    multiLineStr.append(str);
                                    multiLineStr.append("\n");
                                }
                            }
                        }
                    } else { // end of stream: the server has closed the connection
                        connectionLost(reader, "connection closed by the server");
                    }
                } catch (SocketTimeoutException e) {
                    if (!this.SocketCheck()) {
                        connectionLost(reader, "connection check failed");
                    }
                } catch (IOException e) {
                    connectionLost(reader, "WiT rcvr error");
                }
            }
            if (!socketGood) {
                SystemClock.sleep(500L);        //don't become compute bound here when the socket is down
            }
        }
        comm_thread.heart.stopHeartbeat();
        threaded_application.logging(activityName + ": run(): SocketWiFi exit.");
    }

    // Process one inbound message. A message that cannot be processed is logged and dropped,
    // so that it cannot end the reader thread and stop all inbound processing.
    private void processResponse(String response) {
        try {
            comm_thread.processWifiResponse(response);
        } catch (RuntimeException e) {
            threaded_application.logging('e', activityName + ": processResponse(): unable to process '" + response + "'", e);
        }
    }

    @SuppressLint("StringFormatMatches")
    void Send(String msg) {
        boolean reconInProg = false;
        //reconnect socket if needed
        if (!socketGood || inboundTimeout) {
            if (!reconnectAllowed) {
                threaded_application.logging(activityName + ": send(): connection closed, not sent: " + msg);
                return;
            }
            reconnect();
            reconInProg = true;
        }

        //try to send the message
        if (socketGood) {
            threaded_application.reconnectAttemptCount = 0;

            boolean sent = write(msg);
            if (!sent && !reconInProg && reconnectAllowed) {
                // the connection was lost since the last message: reconnect at once and send this message again,
                // rather than drop it and wait for the next message or heartbeat to notice
                reconnect();
                reconInProg = true;
                sent = socketGood && write(msg);
            }

            if (sent && reconInProg) {
                reconnected();
            }
        }

        if (!socketGood) {
            scheduleReconnect(RECONNECT_RETRY_INTERVAL_MS);     //try connection again shortly
        }
    }

    // Called on the reader thread when reading from the connection shows that it has been lost.
    // Only the current connection counts: a read from one that a reconnection has already replaced is ignored.
    // Reconnection starts without waiting for something to be sent. The first attempt waits one retry interval,
    // as a server that is shutting down closes its connections before it stops accepting new ones.
    private void connectionLost(BufferedReader reader, String reason) {
        if (!socketGood || (reader != inputBR)) {
            return;
        }
        threaded_application.logging(activityName + ": run(): " + reason + ".");
        socketGood = false;
        scheduleReconnect(RECONNECT_RETRY_INTERVAL_MS);
    }

    // Try to re-establish the connection after the delay, on the comm thread.
    // This does not depend on the WiThrottle heartbeat, which the server may have turned off.
    private void scheduleReconnect(long delayMs) {
        if (endRead || !reconnectAllowed || (mainapp.commBundleMessageHandler == null)) {
            return;
        }
        mainapp.commBundleMessageHandler.removeCallbacks(reconnectRetry);
        mainapp.commBundleMessageHandler.postDelayed(reconnectRetry, delayMs);
    }

    private void cancelReconnect() {
        if (mainapp.commBundleMessageHandler != null) {
            mainapp.commBundleMessageHandler.removeCallbacks(reconnectRetry);
        }
    }

    // Runs on the comm thread: one attempt to re-establish a lost connection, repeated until it succeeds
    // or the connection is closed on purpose.
    private void retryReconnect() {
        if (endRead || !reconnectAllowed) {
            return;
        }
        if (socketGood && !inboundTimeout) {    // already re-established, by a send
            return;
        }
        reconnect();
        if (socketGood) {
            reconnected();
        } else {
            scheduleReconnect(RECONNECT_RETRY_INTERVAL_MS);
        }
    }

    // The connection has been re-established.
    private void reconnected() {
        threaded_application.reconnectAttemptCount = 0;
        mainapp.alertCommHandlerWithBundle(message_type.WIT_CON_RECONNECT);   // sends the throttle name and reacquires the locos

        threaded_application.logging(activityName + ": reconnected(): WiT reconnection successful.");
        clearInboundTimeout();
        comm_thread.heart.restartInboundInterval();     //socket is good so restart inbound heartbeat timer
        mainapp.dccexListsRequested = -1; //invalidate the lists
    }

    // The connection is being closed on purpose (disconnect or exit): from now on, losing it is expected,
    // so it is not re-established.
    void stopReconnecting() {
        reconnectAllowed = false;
        cancelReconnect();
    }

    // Write one message to the server.
    // PrintWriter does not throw on I/O errors, so a failed write is found with checkError().
    // Returns false, and marks the socket bad, if the write failed.
    private boolean write(String msg) {
        PrintWriter writer = outputPW;
        if (writer == null) {
            socketGood = false;
            return false;
        }
        boolean failed;
        try {
            writer.println(msg);
            failed = writer.checkError();       // also flushes the writer
        } catch (RuntimeException e) {
            threaded_application.logging('e', activityName + ": send(): WiT xmtr exception.", e);
            failed = true;
        }
        if (failed) {
            threaded_application.logging(activityName + ": send(): WiT xmtr error.");
            socketGood = false;             //output error so force reconnection
            return false;
        }
        comm_thread.heart.restartOutboundInterval();
        return true;
    }

    @SuppressLint("StringFormatMatches")
    private void reconnect() {
        String status;
        if (mainapp.client_address == null) {
            status = mainapp.getApplicationContext().getResources().getString(R.string.statusThreadedAppNotConnected);
            threaded_application.logging(activityName + ": send(): Not Connected: WiT send reconnection attempt: " + threaded_application.reconnectAttemptCount);
        } else if (inboundTimeout) {
            status = mainapp.getApplicationContext().getResources().getString(R.string.statusThreadedAppNoResponse,
                    mainapp.host_ip, Integer.toString(mainapp.port), comm_thread.heart.getInboundInterval(), threaded_application.reconnectAttemptCount);
            threaded_application.logging(activityName + ": send(): No Response: WiT receive reconnection attempt: " + threaded_application.reconnectAttemptCount);
        } else {
            status = mainapp.getApplicationContext().getResources().getString(R.string.statusThreadedAppUnableToConnect, mainapp.host_ip, Integer.toString(mainapp.port), mainapp.client_address);
            threaded_application.logging(activityName + ": send(): Unable to connect: WiT send reconnection attempt: " + threaded_application.reconnectAttemptCount);
        }
        socketGood = false;

        threaded_application.reconnectAttemptCount++;

        Bundle witBundle = new Bundle();
        witBundle.putString(alert_bundle_tag_type.MESSAGE, status);
        mainapp.alertActivitiesWithBundle(message_type.WIT_CON_RETRY, witBundle);

        //perform the reconnection sequence
        this.disconnect(false);             //clean up socket but do not shut down the receiver
        this.connect();                     //attempt to reestablish connection
    }

    // Attempt to determine if the socket connection is still good.
    // unfortunately isConnected returns true if the Socket was disconnected other than by calling close()
    // so on signal loss it still returns true.
    // Eventually we just try to send and handle the IOException if the socket was disconnected.
    boolean SocketCheck() {
        boolean status = clientSocket.isConnected() && !clientSocket.isInputShutdown() && !clientSocket.isOutputShutdown();
        if (status)
            status = HaveNetworkConnection();   // can't trust the socket flags so try something else...
        return status;
    }

    // SocketCheck should determine whether socket connection is good however socket flags sometimes do not get updated
    // so it doesn't work.  This is better than nothing though?
    private boolean HaveNetworkConnection() {
        if (mainapp.prefAllowMobileData) {
            return isNetworkAvailable();
        }
        return LocalNetwork.find(mainapp) != null;
    }

    private Boolean isNetworkAvailable() {
        ConnectivityManager connectivityManager = (ConnectivityManager) mainapp.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (Build.VERSION.SDK_INT >= 23) {
            Network nw = connectivityManager.getActiveNetwork();
            if (nw == null) return false;
            NetworkCapabilities actNw = connectivityManager.getNetworkCapabilities(nw);
            return actNw != null && (actNw.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || actNw.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) || actNw.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) || actNw.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH));
        } else {
            NetworkInfo nwInfo = connectivityManager.getActiveNetworkInfo();
            return nwInfo != null && nwInfo.isConnected();
        }
    }

    boolean SocketGood() {
        return this.socketGood;
    }

    void InboundTimeout() {
        if (++inboundTimeoutRetryCount >= MAX_INBOUND_TIMEOUT_RETRIES) {
            threaded_application.logging(activityName + ": InboundTimeout(): WiT max inbound timeouts");
            inboundTimeout = true;
            inboundTimeoutRetryCount = 0;
            inboundTimeoutRecovery = false;
            // force a 'send' to start the reconnection process
            mainapp.commBundleMessageHandler.postDelayed(comm_thread.heart.outboundHeartbeatTimer, 200L);

        } else {
            threaded_application.logging(activityName + ": InboundTimeout(): WiT inbound timeout " +
                    inboundTimeoutRetryCount + " of " + MAX_INBOUND_TIMEOUT_RETRIES);
            // heartbeat should trigger a WiT reply so force that now
            inboundTimeoutRecovery = true;

            mainapp.commBundleMessageHandler.post(comm_thread.heart.outboundHeartbeatTimer);
        }
    }

    void clearInboundTimeout() {
        inboundTimeout = false;
        inboundTimeoutRecovery = false;
        inboundTimeoutRetryCount = 0;
    }

    public static String replaceAnglesInQuotes(String input) {
        return DccexText.replaceAnglesInQuotes(input);
    }
}
