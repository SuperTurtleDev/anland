#define _GNU_SOURCE
#include "awl_camera_shm.h"
#include <assert.h>
#include <stdio.h>
#include <sys/mman.h>
#include <unistd.h>

int main(void) {
    uint8_t y[22]={0,1,2,3,99,99,4,5,6,7,99,99,8,9,10,11,99,99,12,13,14,15};
    uint8_t uv[8]={16,20,17,21,18,22,19,23};
    struct awl_camera_plane planes[3]={{y,sizeof(y),6,1},{uv,7,4,2},{uv+1,7,4,2}};
    uint8_t dst[32];memset(dst,0xa5,sizeof(dst));
    assert(awl_camera_copy(dst,sizeof(dst),AWL_CAMERA_I420,4,4,planes));
    for(int i=0;i<24;i++)assert(dst[i]==i);
    for(int i=24;i<32;i++)assert(dst[i]==0xa5);
    assert(awl_camera_copy(dst,sizeof(dst),AWL_CAMERA_NV12,4,4,planes));
    assert(!memcmp(dst,y,4) && !memcmp(dst+16,uv,8));
    planes[2].size=6;memset(dst,0xa5,sizeof(dst));
    assert(!awl_camera_copy(dst,sizeof(dst),AWL_CAMERA_I420,4,4,planes));
    for(int i=0;i<32;i++)assert(dst[i]==0xa5);
    planes[2].size=7;planes[0].row=3;
    assert(!awl_camera_copy(dst,sizeof(dst),AWL_CAMERA_I420,4,4,planes));
    planes[0].row=6;
    assert(!awl_camera_copy(dst,23,AWL_CAMERA_I420,4,4,planes));
    assert(!awl_camera_size(AWL_CAMERA_I420,3,4));
    assert(!awl_camera_size(AWL_CAMERA_I420,INT32_MAX,INT32_MAX));
    assert(!awl_camera_size(0,4,4));
    int fd=memfd_create("camera-test",MFD_CLOEXEC|MFD_ALLOW_SEALING);assert(fd>=0);
    assert(!ftruncate(fd,24));assert(!awl_camera_shm_valid(fd,24));
    assert(!fcntl(fd,F_ADD_SEALS,F_SEAL_SHRINK));assert(awl_camera_shm_valid(fd,24));
    assert(ftruncate(fd,23)<0);assert(!awl_camera_shm_valid(fd,25));
    char name[64];snprintf(name,sizeof(name),"/proc/self/fd/%d",fd);
    int ro=open(name,O_RDONLY);assert(ro>=0);assert(!awl_camera_shm_valid(ro,24));close(ro);
    assert(!fcntl(fd,F_ADD_SEALS,F_SEAL_WRITE));assert(!awl_camera_shm_valid(fd,24));close(fd);
    puts("PASS padded/pixel-strided I420/NV12, bounds, seals and read-only SHM");
}
