import { createRouter, createWebHistory } from 'vue-router'

const routes = [
  {
    path: '/',
    component: () => import('@/layout/SimLayout.vue'),
    children: [
      {
        path: '',
        name: 'Dashboard',
        component: () => import('@/views/dashboard/DashboardView.vue'),
        meta: { title: '驾驶舱' },
      },
      {
        path: 'journey',
        name: 'Journey',
        component: () => import('@/views/journey/JourneyView.vue'),
        meta: { title: '门诊链路' },
      },
      {
        path: 'emergency',
        name: 'Emergency',
        component: () => import('@/views/emergency/EmergencyView.vue'),
        meta: { title: '急诊动线' },
      },
      {
        path: 'infusion',
        name: 'Infusion',
        component: () => import('@/views/infusion/InfusionView.vue'),
        meta: { title: '输液室' },
      },
      {
        path: 'robot',
        name: 'RobotDispatch',
        component: () => import('@/views/robot/RobotDispatchView.vue'),
        meta: { title: '机器人调度' },
      },
      {
        path: 'imaging',
        name: 'Imaging',
        component: () => import('@/views/imaging/ImagingView.vue'),
        meta: { title: '影像设备' },
      },
      {
        path: 'imaging-journey',
        name: 'ImagingJourney',
        component: () => import('@/views/imaging/ImagingJourneyView.vue'),
        meta: { title: '影像链路' },
      },
      {
        path: 'devices',
        name: 'Devices',
        component: () => import('@/views/devices/DevicesView.vue'),
        meta: { title: '设备遥测总览' },
      },
      {
        path: 'trace',
        name: 'Trace',
        component: () => import('@/views/trace/TraceView.vue'),
        meta: { title: '留痕追溯' },
      },
    ],
  },
]

const router = createRouter({
  history: createWebHistory(import.meta.env.BASE_URL),
  routes,
})

export default router
