#define _GNU_SOURCE
#define main unused_gyroprobe_main
#include "gyroprobe.c"
#undef main

#include <sys/file.h>
#include <sys/un.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <poll.h>
#include <limits.h>

#define SOCKET_PATH "/data/local/tmp/dt_gyrobridge_prod.sock"
#define LOCK_PATH   "/data/local/tmp/dt_gyrobridge_prod.lock"
#define BIAS_PATH   "/data/local/tmp/dt_gyro_bias_prod.txt"
#define SAMPLE_MAX_ERRORS 5
#define BIAS_LIMIT 0.25

/* Engineering deployment on a userdebug Android build:
 * - one process holding an exclusive flock, one loopback UNIX socket;
 * - SO_PEERCRED app UID verification, mode 0600 (no TCP/static token);
 * - IMU gyro powered only while a real client is connected;
 * - a separate forked failsafe checks CTRL2_G if service is killed.
 * This remains a prototype. OEM signed service / HAL required for production.
 */
static int listen_fd=-1, lock_fd=-1, peer_fd=-1;
static uid_t trusted_uid=0;
static double bias[3];

static int valid_app_uid(const char *s,uid_t *out){
    char *end=NULL;
    if(!s || !*s)return 0;
    errno=0;
    long n=strtol(s,&end,10);
    if(errno || *end || n<10000 || n>99999)return 0;
    *out=(uid_t)n;return 1;
}
static void close_peer(void){
    if(peer_fd>=0){close(peer_fd);peer_fd=-1;}
}
static void stop_sensor(void){
    if(fd>=0){
        if(initialized)restore();
        else{close(fd);fd=-1;}
    }
    initialized=0;
}
static void cleanup(void){
    close_peer();
    stop_sensor();
    if(listen_fd>=0){close(listen_fd);listen_fd=-1;unlink(SOCKET_PATH);}
    if(lock_fd>=0){close(lock_fd);lock_fd=-1;}
}
static int read_bias(void){
    struct stat st;
    if(stat(BIAS_PATH,&st)!=0 || st.st_uid!=0 || (st.st_mode&0022)!=0){
        fprintf(stderr,"CALIBRATION_REJECTED: insecure/missing bias file\n");
        return -1;
    }
    FILE *f=fopen(BIAS_PATH,"r");
    if(!f)return -1;
    int n=fscanf(f,"%lf %lf %lf",&bias[0],&bias[1],&bias[2]);
    fclose(f);
    if(n!=3)return -1;
    for(int i=0;i<3;i++){
        if(!isfinite(bias[i]) || fabs(bias[i])>BIAS_LIMIT)return -1;
    }
    fprintf(stderr,"CALIBRATION_OK x=%+.7f y=%+.7f z=%+.7f rad/s\n",bias[0],bias[1],bias[2]);
    return 0;
}
static int open_imu(void){
    fd=open(BUS_PATH,O_RDWR|O_CLOEXEC);
    if(fd<0){perror("OPEN_IMU");return -1;}
    uint8_t id=0,c1=0,c2=0,c3=0,c5=0;
    if(read8(WHOAMI,&id) || read8(CTRL1_XL,&c1) ||
       read8(CTRL2_G,&c2) || read8(CTRL3_C,&c3) || read8(CTRL5_C,&c5) ||
       id!=0x6a || c1!=0x40 || c2!=0x00 || c5!=0x00 || (c3&0x04)==0){
        fprintf(stderr,"PREFLIGHT_REJECT id=%02x c1=%02x c2=%02x c3=%02x c5=%02x\n",
                id,c1,c2,c3,c5);
        stop_sensor();return -1;
    }
    previous_ctrl2=c2;
    if(write8(CTRL2_G,CTRL2_104HZ_FS2000)!=0){
        perror("ENABLE_IMU");stop_sensor();return -1;
    }
    initialized=1;
    uint8_t verify=0;
    if(read8(CTRL2_G,&verify)!=0 || verify!=CTRL2_104HZ_FS2000){
        fprintf(stderr,"ENABLE_VERIFY_FAILED\n");stop_sensor();return -1;
    }
    struct timespec settling={.tv_sec=0,.tv_nsec=150000000L};
    nanosleep(&settling,NULL);
    return 0;
}
static void watchdog(pid_t daemon_pid){
    setsid();
    if(listen_fd>=0)close(listen_fd);
    if(lock_fd>=0)close(lock_fd);
    if(peer_fd>=0)close(peer_fd);
    /* Fork child has no active I2C fd at daemon startup. */
    while(1){
        struct timespec pause={.tv_sec=1,.tv_nsec=0};
        nanosleep(&pause,NULL);
        if(kill(daemon_pid,0)==0 || errno!=ESRCH)continue;
        int wfd=open(BUS_PATH,O_RDWR|O_CLOEXEC);
        if(wfd>=0){
            fd=wfd;
            uint8_t who=0,state=0,verify=0xff;
            if(read8(WHOAMI,&who)==0 && read8(CTRL2_G,&state)==0 &&
               who==0x6a && state==CTRL2_104HZ_FS2000){
                int ok=(write8(CTRL2_G,0x00)==0 && read8(CTRL2_G,&verify)==0 && verify==0x00);
                fprintf(stderr,"WATCHDOG_CRASH_RESTORE status=%s\n",ok?"OK":"FAILED");
            }
            close(wfd);fd=-1;
        }
        _exit(0);
    }
}
static int serve_client(void){
    struct ucred credentials={0};
    socklen_t n=sizeof(credentials);
    if(getsockopt(peer_fd,SOL_SOCKET,SO_PEERCRED,&credentials,&n)!=0 ||
       credentials.uid!=trusted_uid){
        fprintf(stderr,"PEER_DENIED uid=%ld expected=%ld\n",
            (long)credentials.uid,(long)trusted_uid);
        return 0;
    }
    fprintf(stderr,"PEER_AUTHENTICATED uid=%ld\n",(long)credentials.uid);
    if(read_bias()!=0 || open_imu()!=0)return 0;
    int count=0,errors=0,dropped=0;
    long long due=monotonic_ns();
    while(!stop_flag){
        uint8_t raw[6];
        if(transfer(OUTX_L_G,raw,6,0)!=0){
            errors++;
            if(errors>=SAMPLE_MAX_ERRORS)break;
        }else{
            int16_t x=read_s16(raw),y=read_s16(raw+2),z=read_s16(raw+4);
            long long stamp=monotonic_ns();
            const double scale=0.0012217304763960306;
            char buf[160];
            int len=snprintf(buf,sizeof(buf),"%d,%lld,%.7f,%.7f,%.7f\n",
                count,stamp,x*scale-bias[0],y*scale-bias[1],z*scale-bias[2]);
            if(len<=0 || len>=(int)sizeof(buf))break;
            ssize_t sent=send(peer_fd,buf,(size_t)len,MSG_DONTWAIT|MSG_NOSIGNAL);
            if(sent!=len){
                dropped++;
                /* End stream on backpressure; client can reconnect safely. */
                break;
            }
            count++;
        }
        due+=SAMPLE_PERIOD_NS;
        long long now=monotonic_ns();
        if(now>due+2*SAMPLE_PERIOD_NS)due=now+SAMPLE_PERIOD_NS;
        struct timespec next={.tv_sec=due/NS_PER_S,.tv_nsec=due%NS_PER_S};
        clock_nanosleep(CLOCK_MONOTONIC,TIMER_ABSTIME,&next,NULL);
    }
    fprintf(stderr,"SESSION_END samples=%d i2c_errors=%d dropped=%d\n",count,errors,dropped);
    fflush(stderr);
    stop_sensor();
    return errors?1:0;
}
int main(int argc,char **argv){
    if(argc!=2 || !valid_app_uid(argv[1],&trusted_uid) || geteuid()!=0){
        fprintf(stderr,"USAGE: run as root: gyrobridge_prod <android-app-uid>\n");
        return 2;
    }
    umask(0077);
    signal(SIGINT,on_signal);signal(SIGTERM,on_signal);signal(SIGHUP,on_signal);
    signal(SIGPIPE,SIG_IGN);signal(SIGCHLD,SIG_IGN);
    lock_fd=open(LOCK_PATH,O_CREAT|O_RDWR|O_CLOEXEC,0600);
    if(lock_fd<0 || flock(lock_fd,LOCK_EX|LOCK_NB)!=0){
        fprintf(stderr,"ANOTHER_BRIDGE_ACTIVE\n");return 3;
    }
    struct stat st;
    if(lstat(SOCKET_PATH,&st)==0 && !S_ISSOCK(st.st_mode)){
        fprintf(stderr,"SOCKET_PATH_NOT_SOCKET\n");return 4;
    }
    unlink(SOCKET_PATH);
    listen_fd=socket(AF_UNIX,SOCK_STREAM|SOCK_CLOEXEC,0);
    if(listen_fd<0){perror("socket");return 5;}
    struct sockaddr_un addr={.sun_family=AF_UNIX};
    strncpy(addr.sun_path,SOCKET_PATH,sizeof(addr.sun_path)-1);
    if(bind(listen_fd,(struct sockaddr *)&addr,sizeof(addr))<0 ||
       chown(SOCKET_PATH,trusted_uid,trusted_uid)!=0 ||
       chmod(SOCKET_PATH,0600)!=0 ||
       listen(listen_fd,2)!=0){
        perror("socket setup");cleanup();return 6;
    }
    /* The independent watchdog is a different process group and retains no
       socket or flock descriptors, so a daemon crash can release the lock. */
    const pid_t daemon_pid=getpid();
    pid_t guard=fork();
    if(guard<0){perror("watchdog fork");cleanup();return 7;}
    if(guard==0){watchdog(daemon_pid);_exit(0);}
    fprintf(stderr,"READY_GYROBRIDGE_PROD uid=%ld socket=%s watchdog=%ld\n",
            (long)trusted_uid,SOCKET_PATH,(long)guard);
    fflush(stderr);
    while(!stop_flag){
        struct pollfd pfd={.fd=listen_fd,.events=POLLIN};
        int ready=poll(&pfd,1,1000);
        if(ready<0){if(errno==EINTR)continue;break;}
        if(!ready)continue;
        if(!(pfd.revents&POLLIN))continue;
        peer_fd=accept4(listen_fd,NULL,NULL,SOCK_CLOEXEC);
        if(peer_fd<0)continue;
        (void)serve_client();
        close_peer();
        stop_sensor();
    }
    cleanup();
    fprintf(stderr,"DAEMON_EXIT_CLEAN\n");
    return 0;
}
