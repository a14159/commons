package io.contek.invoker.commons.actor.http;

import javax.net.SocketFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;

public class TcpSocketFactory extends SocketFactory {

  private final SocketFactory delegate = SocketFactory.getDefault();

  static Socket configure(Socket s) throws SocketException {
    try {
      s.setTcpNoDelay(true);      // Disable Nagle
      s.setKeepAlive(true);       // Enable TCP keepalive
      return s;
    } catch (SocketException | RuntimeException e) {
      try {
        s.close();
      } catch (IOException | RuntimeException closeException) {
        e.addSuppressed(closeException);
      }
      throw e;
    }
  }

  @Override
  public Socket createSocket() throws IOException {
    return configure(delegate.createSocket());
  }

  @Override
  public Socket createSocket(String host, int port) throws IOException {
    return configure(delegate.createSocket(host, port));
  }

  @Override
  public Socket createSocket(String host, int port,
                             InetAddress local, int localPort) throws IOException {
    return configure(delegate.createSocket(host, port, local, localPort));
  }

  @Override
  public Socket createSocket(InetAddress host, int port) throws IOException {
    return configure(delegate.createSocket(host, port));
  }

  @Override
  public Socket createSocket(InetAddress host, int port,
                             InetAddress local, int localPort) throws IOException {
    return configure(delegate.createSocket(host, port, local, localPort));
  }
}
