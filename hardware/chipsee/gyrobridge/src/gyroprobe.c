#define _POSIX_C_SOURCE 200809L
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

/* Android native I2C proof-of-concept. No vendor/boot/system changes. */
#define I2C_RDWR 0x0707
#define I2C_M_RD 0x0001
#define BUS_PATH "/dev/i2c-2"
#define CHIP_ADDR 0x6a
#define WHOAMI 0x0f
#define CTRL1_XL 0x10
#define CTRL2_G 0x11
#define CTRL3_C 0x12
#define CTRL5_C 0x14
#define OUTX_L_G 0x22
#define CTRL2_104HZ_FS2000 0x4c
#define SAMPLE_PERIOD_NS 9615385L
#define NS_PER_S 1000000000LL

typedef struct {uint16_t addr, flags, len; uint8_t *buf;} I2cMsg;
typedef struct {I2cMsg *msgs; uint32_t nmsgs;} I2cRdwr;
static volatile sig_atomic_t stop_flag=0;
static int fd=-1, initialized=0;
static uint8_t previous_ctrl2=0;
static void on_signal(int sig){(void)sig;stop_flag=1;}
static int transfer(uint8_t reg,uint8_t *bytes,size_t n,int write_op){
    uint8_t command=reg; I2cMsg msgs[2];
    msgs[0]=(I2cMsg){CHIP_ADDR,0,1,&command};
    if(write_op){msgs[0].len=2; uint8_t payload[2]={reg,bytes[0]};
        msgs[0].buf=payload;
        I2cRdwr rdwr={msgs,1};
        return ioctl(fd,I2C_RDWR,&rdwr)>=0?0:-1;
    }
    msgs[1]=(I2cMsg){CHIP_ADDR,I2C_M_RD,(uint16_t)n,bytes};
    I2cRdwr rdwr={msgs,2};
    return ioctl(fd,I2C_RDWR,&rdwr)>=0?0:-1;
}
static int read8(uint8_t reg,uint8_t *v){return transfer(reg,v,1,0);}
static int write8(uint8_t reg,uint8_t v){return transfer(reg,&v,1,1);}
static long long monotonic_ns(void){
    struct timespec t;clock_gettime(CLOCK_MONOTONIC,&t);
    return (long long)t.tv_sec*NS_PER_S+t.tv_nsec;
}
static void restore(void){
    if(fd>=0 && initialized){
        int rc=write8(CTRL2_G,previous_ctrl2);
        uint8_t verify=0xff;
        if(rc==0)rc=read8(CTRL2_G,&verify);
        fprintf(stderr,"RESTORE_CTRL2_G expected=0x%02x actual=0x%02x status=%s\n",
          previous_ctrl2,verify,rc==0&&verify==previous_ctrl2?"OK":"FAILED");
        fflush(stderr);
    }
    if(fd>=0){close(fd);fd=-1;}
}
static int16_t read_s16(const uint8_t *b){
    return (int16_t)((unsigned)b[0]|((unsigned)b[1]<<8));
}
int main(int argc,char **argv){
    int seconds=12; int hz=104;
    if(argc>=2)seconds=atoi(argv[1]);
    if(seconds<1 || seconds>30){fprintf(stderr,"USAGE gyroprobe [seconds 1..30], default 12\n");return 2;}
    signal(SIGINT,on_signal); signal(SIGTERM,on_signal); signal(SIGHUP,on_signal);
    fd=open(BUS_PATH,O_RDWR|O_CLOEXEC);
    if(fd<0){perror("open I2C");return 3;}
    uint8_t id=0,c1=0,c2=0,c3=0,c5=0;
    if(read8(WHOAMI,&id)||read8(CTRL1_XL,&c1)||read8(CTRL2_G,&c2)||
       read8(CTRL3_C,&c3)||read8(CTRL5_C,&c5)){
        perror("read preconditions");close(fd);return 4;
    }
    fprintf(stderr,"PREFLIGHT whoami=0x%02x ctrl1=0x%02x ctrl2=0x%02x ctrl3=0x%02x ctrl5=0x%02x\n",id,c1,c2,c3,c5);
    if(id!=0x6a || c2!=0x00 || c5!=0x00 || c1!=0x40 || (c3&0x04)==0){
        fprintf(stderr,"REFUSE unexpected registers; no changes made\n");close(fd);return 5;
    }
    previous_ctrl2=c2;
    if(write8(CTRL2_G,CTRL2_104HZ_FS2000)!=0){perror("enable gyro");close(fd);return 6;}
    initialized=1;
    atexit(restore);
    uint8_t verify=0;
    if(read8(CTRL2_G,&verify)||verify!=CTRL2_104HZ_FS2000){
        fprintf(stderr,"FAILED TO VERIFY ENABLE 0x%02x\n",verify);return 7;
    }
    struct timespec stabilization={.tv_sec=0,.tv_nsec=150000000L};
    nanosleep(&stabilization,NULL);
    long long start=monotonic_ns(),due=start;
    int count=0,io_errors=0,lost_schedule=0;
    /* 70 mdps/LSB for ±2000 dps; radians/sec = LSB * 0.07 * pi/180 */
    const double to_rads=0.0012217304763960306;
    printf("seq,monotonic_ns,elapsed_ms,raw_x,raw_y,raw_z,rad_s_x,rad_s_y,rad_s_z\n");
    fflush(stdout);
    const long long end=start+(long long)seconds*NS_PER_S;
    while(!stop_flag && monotonic_ns()<end){
        uint8_t raw[6];
        if(transfer(OUTX_L_G,raw,6,0)==0){
            int16_t x=read_s16(raw),y=read_s16(raw+2),z=read_s16(raw+4);
            long long t=monotonic_ns();
            printf("%d,%lld,%.3f,%d,%d,%d,%.7f,%.7f,%.7f\n",
             count,t,(t-start)/1e6,x,y,z,x*to_rads,y*to_rads,z*to_rads);
            count++;
        }else{io_errors++;if(io_errors>=5){fprintf(stderr,"ABORT 5 I2C failures\n");break;}}
        due+=SAMPLE_PERIOD_NS;
        long long now=monotonic_ns();
        if(now>due+3*SAMPLE_PERIOD_NS){lost_schedule++;due=now+SAMPLE_PERIOD_NS;}
        struct timespec next={.tv_sec=due/NS_PER_S,.tv_nsec=due%NS_PER_S};
        clock_nanosleep(CLOCK_MONOTONIC,TIMER_ABSTIME,&next,NULL);
    }
    fflush(stdout);
    fprintf(stderr,"FINISHED samples=%d seconds=%d target_hz=%d io_errors=%d late_resync=%d\n",
       count,seconds,hz,io_errors,lost_schedule);
    return io_errors?8:0;
}
