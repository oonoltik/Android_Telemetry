#define _POSIX_C_SOURCE 200809L
#define main existing_gyroprobe_main
#include "gyroprobe.c"
#undef main
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/time.h>

/* LAB ONLY: single client, loopback-only, short lifetime and test token.
   NOT a production authentication or persistent Android service. */
#define LAB_PORT 17776
#define LAB_TOKEN "DT-GYRO-LAB-LOCAL-ONLY"
static int server_fd=-1,client_fd=-1;
static void close_sockets(void){
    if(client_fd>=0){close(client_fd);client_fd=-1;}
    if(server_fd>=0){close(server_fd);server_fd=-1;}
}
static void socket_event(void){
    if(client_fd>=0)return;
    struct sockaddr_in peer; socklen_t peer_len=sizeof(peer);
    int c=accept(server_fd,(struct sockaddr*)&peer,&peer_len);
    if(c<0){if(errno!=EAGAIN && errno!=EWOULDBLOCK)perror("accept");return;}
    struct timeval tv={.tv_sec=0,.tv_usec=300000};
    setsockopt(c,SOL_SOCKET,SO_RCVTIMEO,&tv,sizeof(tv));
    char auth[128]; ssize_t n=recv(c,auth,sizeof(auth)-1,0);
    if(n<=0){close(c);return;}
    auth[n]=0;
    if(strncmp(auth,LAB_TOKEN "\n",strlen(LAB_TOKEN)+1)!=0){
       fprintf(stderr,"DENIED_UNAUTHORIZED_CLIENT\n");close(c);return;
    }
    int flags=fcntl(c,F_GETFL);
    fcntl(c,F_SETFL,flags|O_NONBLOCK);
    client_fd=c;
    fprintf(stderr,"CLIENT_AUTHENTICATED_LOOPBACK\n");
}
int main(int argc,char **argv){
    int seconds=20;
    if(argc>1)seconds=atoi(argv[1]);
    if(seconds<1 || seconds>60){fprintf(stderr,"USAGE gyrobridge [seconds <= 60]\n");return 2;}
    signal(SIGINT,on_signal);signal(SIGTERM,on_signal);signal(SIGHUP,on_signal);
    fd=open(BUS_PATH,O_RDWR|O_CLOEXEC);
    if(fd<0){perror("open i2c");return 3;}
    uint8_t id,c1,c2,c3,c5;
    if(read8(WHOAMI,&id)||read8(CTRL1_XL,&c1)||read8(CTRL2_G,&c2)||
       read8(CTRL3_C,&c3)||read8(CTRL5_C,&c5)){
       perror("read preflight");close(fd);return 4;
    }
    if(id!=0x6a || c1!=0x40 || c2!=0x00 || c5!=0x00 || (c3&0x04)==0){
       fprintf(stderr,"PRECHECK_REJECTED id=%02x ctrl1=%02x ctrl2=%02x ctrl3=%02x ctrl5=%02x\n",id,c1,c2,c3,c5);
       close(fd);return 5;
    }
    server_fd=socket(AF_INET,SOCK_STREAM|SOCK_CLOEXEC,0);
    if(server_fd<0){perror("socket");close(fd);return 6;}
    int enable=1;setsockopt(server_fd,SOL_SOCKET,SO_REUSEADDR,&enable,sizeof(enable));
    struct sockaddr_in address={.sin_family=AF_INET,.sin_port=htons(LAB_PORT)};
    address.sin_addr.s_addr=htonl(INADDR_LOOPBACK);
    if(bind(server_fd,(struct sockaddr*)&address,sizeof(address))<0 ||
      listen(server_fd,1)<0){perror("bind/listen");close_sockets();close(fd);return 7;}
    int old_flags=fcntl(server_fd,F_GETFL);
    fcntl(server_fd,F_SETFL,old_flags|O_NONBLOCK);
    previous_ctrl2=c2;
    if(write8(CTRL2_G,CTRL2_104HZ_FS2000)<0){
       perror("enable gyro");close_sockets();close(fd);return 8;
    }
    initialized=1;atexit(restore);
    uint8_t check=0;
    if(read8(CTRL2_G,&check)<0||check!=CTRL2_104HZ_FS2000){fprintf(stderr,"ENABLE_FAILED\n");close_sockets();return 9;}
    struct timespec settling={.tv_nsec=150000000L};nanosleep(&settling,NULL);
    long long start=monotonic_ns(),due=start,deadline=start+(long long)seconds*NS_PER_S;
    int count=0,failed=0,dropped=0;
    fprintf(stderr,"READY gyrobridge port=127.0.0.1:%d seconds=%d\n",LAB_PORT,seconds);
    while(!stop_flag && monotonic_ns()<deadline){
       socket_event();
       uint8_t raw[6];
       if(transfer(OUTX_L_G,raw,6,0)==0){
         long long now=monotonic_ns();
         int16_t x=read_s16(raw),y=read_s16(raw+2),z=read_s16(raw+4);
         char data[200];
         int len=snprintf(data,sizeof(data),"%d,%lld,%.7f,%.7f,%.7f\n",
            count,now,x*0.0012217304763960306,y*0.0012217304763960306,z*0.0012217304763960306);
         if(client_fd>=0){
            ssize_t sent=send(client_fd,data,(size_t)len,MSG_DONTWAIT|MSG_NOSIGNAL);
            if(sent!=len){dropped++;if(sent<0 && errno!=EAGAIN && errno!=EWOULDBLOCK){close(client_fd);client_fd=-1;}}
         }
         count++;
       }else{failed++;if(failed>=5)break;}
       due+=SAMPLE_PERIOD_NS;
       long long now=monotonic_ns();
       if(now>due+2*SAMPLE_PERIOD_NS)due=now+SAMPLE_PERIOD_NS;
       struct timespec next={.tv_sec=due/NS_PER_S,.tv_nsec=due%NS_PER_S};
       clock_nanosleep(CLOCK_MONOTONIC,TIMER_ABSTIME,&next,NULL);
    }
    fprintf(stderr,"FINISHED samples=%d errors=%d dropped_socket_frames=%d\n",count,failed,dropped);
    close_sockets();
    return failed?10:0;
}
