import DeviceInfo from 'react-native-device-info';

/**
 * User-Agent for outbound Hugging Face requests (API + model downloads).
 * The `(ai.vtlop3n)` token is a fixed attribution key on both platforms.
 */
export const hfUserAgent = (): string =>
  `VTLOp3n/${DeviceInfo.getVersion()} (ai.vtlop3n)`;
