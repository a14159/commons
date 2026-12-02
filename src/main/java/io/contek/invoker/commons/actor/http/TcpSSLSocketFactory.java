package io.contek.invoker.commons.actor.http;

import javax.annotation.Nullable;
import javax.net.ssl.*;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.security.KeyManagementException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;

public class TcpSSLSocketFactory extends SSLSocketFactory {

  private static final X509TrustManager DEFAULT_TRUST_MANAGER = createDefaultTrustManager();
  private static final SSLSocketFactory DELEGATE = createDefaultSocketFactory();

  private static SSLSocketFactory createDefaultSocketFactory() {
    try {
      SSLContext sslContext = SSLContext.getInstance("TLS");
      sslContext.init(null, new TrustManager[] {DEFAULT_TRUST_MANAGER}, null);
      return sslContext.getSocketFactory();
    } catch (NoSuchAlgorithmException | KeyManagementException e) {
      throw new IllegalStateException("Failed to initialize default SSLSocketFactory", e);
    }
  }

  public static X509TrustManager getDefaultTrustManager() {
    return DEFAULT_TRUST_MANAGER;
  }

  private static X509TrustManager createDefaultTrustManager() {
    try {
      TrustManagerFactory tmf = TrustManagerFactory.getInstance(
        TrustManagerFactory.getDefaultAlgorithm()
      );
      tmf.init((KeyStore) null);
      return findX509TrustManager(tmf.getTrustManagers());
    } catch (NoSuchAlgorithmException | KeyStoreException e) {
      throw new IllegalStateException("Failed to initialize default X509TrustManager", e);
    }
  }

  static X509TrustManager findX509TrustManager(@Nullable TrustManager[] trustManagers) {
    if (trustManagers != null) {
      for (TrustManager trustManager : trustManagers) {
        if (trustManager instanceof X509TrustManager x509TrustManager) {
          return x509TrustManager;
        }
      }
    }
    throw new IllegalStateException(
        "No default X509TrustManager found: " + Arrays.toString(trustManagers));
  }

  @Override
  public String[] getDefaultCipherSuites() {
    return DELEGATE.getDefaultCipherSuites();
  }

  @Override
  public String[] getSupportedCipherSuites() {
    return DELEGATE.getSupportedCipherSuites();
  }

  @Override
  public Socket createSocket(Socket s, String host, int port, boolean autoClose) throws IOException {
    return TcpSocketFactory.configure(DELEGATE.createSocket(s, host, port, autoClose));
  }

  @Override
  public Socket createSocket(String host, int port) throws IOException {
    return TcpSocketFactory.configure(DELEGATE.createSocket(host, port));
  }

  @Override
  public Socket createSocket(String host, int port,
                             InetAddress local, int localPort) throws IOException {
    return TcpSocketFactory.configure(DELEGATE.createSocket(host, port, local, localPort));
  }

  @Override
  public Socket createSocket(InetAddress host, int port) throws IOException {
    return TcpSocketFactory.configure(DELEGATE.createSocket(host, port));
  }

  @Override
  public Socket createSocket(InetAddress host, int port,
                             InetAddress local, int localPort) throws IOException {
    return TcpSocketFactory.configure(DELEGATE.createSocket(host, port, local, localPort));
  }
}
