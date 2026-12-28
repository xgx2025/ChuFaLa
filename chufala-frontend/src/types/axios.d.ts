import 'axios';

declare module 'axios' {
  export interface AxiosRequestConfig {
    skipInterceptors?: boolean;
    session?: number;
    renewed?: boolean;
    quiet?: boolean;
  }
}
